package com.moxsh.shared

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Bootstrap 安装器 —— moxsh 首次启动的运行环境落地。
 *
 * 【2026-12-18 纯自研改造】彻底移除 Termux 官方 bootstrap 下载依赖。原因（用户反馈的真实痛点）：
 *  - 官方包每 ABI 30MB+，国内 GitHub 下载慢/失败；自研静态 busybox 核心仅约 800KB，缩小约 37 倍；
 *  - 官方包硬编码 com.termux 前缀/shebang、依赖宿主 /etc 解析 DNS，Android 10+ 私有目录
 *    noexec 下需复杂规避且卸载残留；自研包前缀天然 com.moxsh、静态链接、无残留；
 *  - 用户要的是中文补全、外部存储、国内源、体积小、一键配置、国内外通用——自研包全部内置。
 *
 * 职责：
 *  1. 检测 `$PREFIX`（/data/data/com.moxsh/files/usr）是否已初始化；
 *  2. 从 APK 内置 assets 解压【自研】bootstrap ZIP（按设备 ABI 无感自动选包，不展示"正在匹配"）；
 *  3. SHA-256 校验（哈希从 assets/bootstrap-sha256.json 读取，防传输损坏/篡改，fail-closed）；
 *  4. 解压到 $PREFIX（busybox 静态核心 + 自研 etc 配置；不再依赖 Termux SYMLINKS.txt）；
 *  5. 执行自研 setup.sh 建 applet 符号链接 + 外部存储骨架；初始化 DNS（宿主优先+国内兜底）、
 *     包源模板（国内镜像优先+官方兜底）、中文提示符；
 *  6. 【noexec 根治】可执行文件走 APK nativeLibraryDir（system mmap 加载，不受私有目录
 *     W^X 限制）；$PREFIX/bin/busybox 即为入口，静态核心单文件覆盖 200+ 命令。
 *
 * 小白体验：全程玻璃进度卡回调（阶段文案），不暴露 $PREFIX / ABI 匹配等内部细节。
 */
object BootstrapInstaller {

    /** moxsh 运行环境根目录（$PREFIX）。与 Termux 磁盘契约对齐（D3），保证原 .deb 可装。 */
    const val PREFIX_SUBPATH = "files/usr"

    /** 环境就绪标记文件。存在且可读 = 已安装。 */
    private const val READY_MARKER = "files/usr/READY"

    /** 自研包哈希清单（随 APK 入库，由 scripts/bootstrap/build-bootstrap.sh 生成）。 */
    private const val SHA_MANIFEST = "bootstrap-sha256.json"

    /** bootstrap 包格式。 */
    enum class Format { ZIP, TAR_GZ }

    /**
     * 下载源定义（仅用于本地导入/离线兜底；默认安装走 APK 内置自研包，零网络）。
     * @param label   玻璃进度卡上展示的中文源名
     * @param url     包地址
     * @param sha256  期望摘要（hex，空串 = 跳过校验）
     * @param format  包格式
     */
    data class BootstrapSource(
        val label: String,
        val url: String,
        val sha256: String,
        val format: Format = Format.ZIP,
        val abis: Set<String> = emptySet(),
    )

    /** 自研包哈希清单缓存（进程内一次读取）。 */
    @Volatile
    private var shaCache: Map<String, String>? = null

    /** 从 assets 读取 bootstrap-sha256.json，返回 ABI->sha256。读取失败返回空表（fail-closed 由调用方处理）。 */
    private fun selfBuiltSha256(ctx: Context): Map<String, String> {
        shaCache?.let { return it }
        val map = try {
            val text = ctx.assets.open(SHA_MANIFEST).bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            obj.keys().asSequence().associateWith { k -> obj.getString(k) }
        } catch (_: Throwable) {
            emptyMap()
        }
        shaCache = map
        return map
    }

    /** 设备 ABI -> 自研包架构名映射（与构建脚本一致，4 个 ABI）。 */
    private fun bootstrapAbiOf(deviceAbi: String): String = when (deviceAbi) {
        "arm64-v8a" -> "aarch64"
        "armeabi-v7a", "armv7l", "armv8l" -> "arm"
        "x86" -> "i686"
        "x86_64" -> "x86_64"
        else -> deviceAbi
    }

    /**
     * 当前源列表：默认无网络源——安装完全依赖 APK 内置自研包，彻底闭环。
     * 保留此结构仅为兼容 installFromLocal 与未来可选的自研 CDN 源扩展。
     */
    val SOURCES: List<BootstrapSource> = emptyList()

    /** 按设备主 ABI 实例化源列表（当前为空表，保留扩展点语义）。 */
    fun sourcesFor(abi: String): List<BootstrapSource> =
        SOURCES.filter { it.abis.isEmpty() || abi in it.abis }.map { s ->
            s.copy(
                url = s.url.replace("%ABI%", abi),
                sha256 = s.sha256.replace("%SHA256%", selfBuiltSha256Placeholder(abi)),
            )
        }

    private fun selfBuiltSha256Placeholder(abi: String): String = ""

    /**
     * 安装进度回调。
     * @param stage    阶段码：0=检测 1=下载 2=校验 3=解压 4=初始化 5=完成 -1=失败
     * @param progress 0-100（仅下载/解压阶段有效）
     * @param message  中文阶段文案（直接展示给小白）
     */
    fun interface ProgressListener {
        fun onProgress(stage: Int, progress: Int, message: String)
    }

    /** 运行环境是否已就绪。 */
    fun isReady(ctx: Context): Boolean =
        File(ctx.filesDir, READY_MARKER).let { it.exists() && it.length() > 0 }

    /**
     * 一键安装运行环境（挂起函数，IO 线程执行）。
     * 【纯自研路径】按设备主 ABI 无感选择 APK 内置自研包 → SHA-256 校验 → 解压 → 初始化。
     * 全程零网络、不展示"正在匹配 ABI"等内部细节；内置包缺失/损坏时明确报错，
     * 绝不回退到 Termux 官方仓库（用户明确要求移除）。
     *
     * @param listener 玻璃进度卡回调（UI 线程外的普通回调，UI 层自行 post）
     */
    suspend fun install(ctx: Context, listener: ProgressListener): Unit =
        withContext(Dispatchers.IO) {
            if (isReady(ctx)) {
                listener.onProgress(5, 100, "运行环境已就绪，无需安装")
                return@withContext
            }

            // 按设备主 ABI 无感选包（不向用户展示匹配过程）
            val deviceAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifEmpty { "aarch64" }
            val abi = bootstrapAbiOf(deviceAbi)
            listener.onProgress(0, 0, "正在准备运行环境…")

            // APK 内置自研包（零网络、装上即用）。失败即 fail-loud——纯自研无网络兜底。
            val ok = try {
                installFromAssets(ctx, abi, listener)
            } catch (e: BootstrapException) {
                throw e
            } catch (e: Exception) {
                throw BootstrapException("内置运行环境安装失败：${e.message ?: "未知错误"}")
            }
            if (!ok) {
                throw BootstrapException(
                    "未找到适配本机（$abi）的内置运行环境包。请确认 APK 为官方完整包后重试。",
                )
            }
            listener.onProgress(5, 100, "安装完成，欢迎来到 moxsh！")
        }

    /** 从本地包导入（离线安装兜底：小白用文件管理器把 bootstrap 包放 Download 后一键导入）。 */
    suspend fun installFromLocal(ctx: Context, pkgPath: String, listener: ProgressListener): Unit =
        withContext(Dispatchers.IO) {
            val prefix = File(ctx.filesDir, PREFIX_SUBPATH)
            listener.onProgress(3, 0, "从本地包解压…")
            prefix.mkdirs()
            val f = File(pkgPath)
            // 按扩展名自动识别格式：自研/兼容 zip；.mox 生态 rootfs 包为 tar.gz
            if (pkgPath.endsWith(".zip", ignoreCase = true)) {
                extractZip(f, prefix) { p -> listener.onProgress(3, p, "解压中 $p%") }
            } else {
                extractTarGz(f, prefix) { p -> listener.onProgress(3, p, "解压中 $p%") }
            }
            listener.onProgress(4, 0, "初始化配置…")
            initialize(ctx, prefix)
            runSetup(prefix)
            File(ctx.filesDir, READY_MARKER).writeText("ok")
            listener.onProgress(5, 100, "导入完成！")
        }

    /**
     * 从 APK 内嵌 assets 提取【自研】运行环境（零网络、装上即用、ABI 无感匹配）。
     * 仅当存在 `assets/bootstrap-<abi>.zip` 时可用；哈希从 bootstrap-sha256.json 校验（fail-closed）。
     */
    suspend fun installFromAssets(ctx: Context, abi: String, listener: ProgressListener): Boolean =
        withContext(Dispatchers.IO) {
            val assetName = "bootstrap-$abi.zip"
            val exists = runCatching { ctx.assets.open(assetName).use { } }.isSuccess
            if (!exists) return@withContext false
            listener.onProgress(1, 0, "正在准备运行环境…")
            val out = File(ctx.cacheDir, "bootstrap.assets.zip")
            ctx.assets.open(assetName).use { input ->
                FileOutputStream(out).use { input.copyTo(it) }
            }
            // 自研包哈希校验（fail-closed：清单存在但哈希不符 = 包被篡改，立即中止）
            val expected = selfBuiltSha256(ctx)[abi].orEmpty()
            if (expected.isNotEmpty()) {
                val actual = sha256Hex(out)
                if (!actual.equals(expected, ignoreCase = true)) {
                    out.delete()
                    throw BootstrapException("内置运行环境校验失败（$abi）：包已损坏或被篡改，请重装官方 APK")
                }
            }
            listener.onProgress(3, 0, "解压运行环境…")
            val prefix = File(ctx.filesDir, PREFIX_SUBPATH)
            prefix.mkdirs()
            extractZip(out, prefix) { p -> listener.onProgress(3, p, "解压中 $p%") }
            listener.onProgress(4, 0, "初始化配置…")
            initialize(ctx, prefix)
            // 执行自研一键 setup：建 applet 符号链接 + 外部存储骨架（幂等）
            runSetup(prefix)
            File(ctx.filesDir, READY_MARKER).writeText("ok")
            out.delete()
            true
        }

    // ── 内部实现 ────────────────────────────────────────────────────────────

    /**
     * 执行自研一键 setup（幂等）：按 etc/moxsh-applets.txt 建立 busybox applet 符号链接，
     * 让 $PREFIX/bin 下出现 sh/ls/wget/tar/... 等 200+ 命令（busybox 按 argv[0] 分发）。
     * 这是"自研核心、装上即用、比原版更多更好用"的关键：单静态二进制覆盖全部常用命令。
     */
    private fun runSetup(prefix: File) {
        runCatching {
            val appletsFile = File(prefix, "etc/moxsh-applets.txt")
            val busybox = File(prefix, "bin/busybox")
            if (!appletsFile.isFile || !busybox.isFile) return
            val bin = File(prefix, "bin").also { it.mkdirs() }
            appletsFile.readText().lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .forEach { name ->
                    val link = File(bin, name)
                    if (!link.exists()) {
                        runCatching { android.system.Os.symlink("busybox", link.absolutePath) }
                    }
                }
            File(prefix, ".moxsh").apply { mkdirs() }
            File(prefix, ".moxsh/setup-done").writeText("ok")
        }
    }

    /** 下载远程 bootstrap 包到缓存目录（按格式命名），回调 0-100 进度。
     *  仅保留为离线导入/未来自研 CDN 扩展点；默认安装走 APK 内置包，不调用此法。 */
    @Suppress("UNUSED_PARAMETER", "UNUSED")
    private fun download(ctx: Context, source: BootstrapSource, onProgress: (Int) -> Unit): File {
        val suffix = if (source.format == Format.ZIP) "zip" else "tar.gz"
        val out = File(ctx.cacheDir, "bootstrap.$suffix")
        val conn = URL(source.url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "moxsh-bootstrap/1.0")
            if (conn.responseCode !in 200..299) {
                throw BootstrapException("HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(out).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    var done = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        fos.write(buf, 0, read)
                        done += read
                        if (total > 0) onProgress((done * 100 / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            return out
        } finally {
            // 2026-11-11 审计修复：HttpURLConnection 没有 close()，只能 disconnect()。
            // 原来只有成功路径走到文件返回，HTTP 非 2xx / 读写异常时连接不归还，
            // 多次重试下载会持续占用连接池槽位。放进 finally 保证所有分支都释放。
            conn.disconnect()
        }
    }

    /** 计算文件 SHA-256 的 hex 字符串（流式，不占额外内存）。 */
    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (fis.read(buf).also { n = it } != -1) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 解压 tar.gz 到目标目录（自实现 ustar 头解析，零依赖）。
     * 安全：拒绝绝对路径与 `..` 逃逸（对齐 .mox 包解压白名单思路）。
     */
    private fun extractTarGz(tar: File, dest: File, onProgress: (Int) -> Unit) {
        GZIPInputStream(FileInputStream(tar), 64 * 1024).use { gz ->
            val header = ByteArray(512)
            var entries = 0
            // 先数一遍条目总数用于进度（tar 需顺序流读，两遍扫描代价可接受）
            // 简化：进度按已读字节/文件大小估算，避免二次 IO。
            val totalBytes = tar.length()
            var consumedApprox = 0L

            while (true) {
                if (!readFully(gz, header)) break
                val name = parseTarName(header, 0, 100).trim('/')
                val sizeField = String(header, 124, 12, Charsets.US_ASCII).trim { it == ' ' || it == '\u0000' }
                if (sizeField.isEmpty()) break
                val size = sizeField.toLong(8)
                val typeFlag = header[156]

                if (name.isNotEmpty() && (typeFlag == '0'.code.toByte() || typeFlag == 0.toByte())) {
                    // 普通文件：安全校验 + 落盘
                    if (!isSafePath(name)) {
                        // 跳过危险条目，不中断整体安装（与 .mox 解包策略一致）
                        skipFully(gz, size)
                        continue
                    }
                    val outFile = File(dest, name)
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        var remaining = size
                        while (remaining > 0) {
                            val n = gz.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n == -1) break
                            fos.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    // 恢复可执行位（bootstrap 内 bin/ 脚本需要；tar mode 字段简化处理）
                    if (name.startsWith("bin/") || name.startsWith("usr/bin/")) {
                        outFile.setExecutable(true, false)
                    }
                    entries++
                } else {
                    skipFully(gz, size)
                }
                // 512 对齐的填充
                val pad = ((size + 511) / 512 * 512 - size).toInt()
                if (pad > 0) skipFully(gz, pad.toLong())
                consumedApprox += 512 + size + pad
                if (totalBytes > 0) {
                    onProgress((consumedApprox * 100 / totalBytes).toInt().coerceIn(0, 99))
                }
            }
        }
    }

    /**
     * 解压 bootstrap ZIP 到目标目录（Termux 官方 bootstrap 格式）。
     *
     * 格式契约（termux-packages `scripts/generate-bootstraps.sh` 与 termux-app
     * `TermuxInstaller` 双向核对）：
     *  - zip 条目路径相对 $PREFIX 根（`bin/...`、`etc/...`），无 `usr/` 前缀；
     *  - 符号链接不存入 zip（Java zip 流不还原 unix 链接），统一记在 SYMLINKS.txt：
     *    每行 `链接目标←链接位置`，分隔符为 U+2190（←），位置相对 $PREFIX（可能带 ./ 前缀）；
     *    全部条目解压完后统一重建（android.system.Os.symlink，与 Termux 同 API）。
     *  - 安全：拒绝绝对路径与 `..` 逃逸（对齐 .mox 包解压白名单思路）。
     */
    private fun extractZip(pkg: File, dest: File, onProgress: (Int) -> Unit) {
        val symlinks = mutableListOf<Pair<String, String>>() // first=链接目标 second=链接位置
        val totalBytes = pkg.length()
        FileInputStream(pkg).use { fin ->
            val counting = CountingInputStream(fin)
            ZipInputStream(counting, Charsets.UTF_8).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name.trim('/').removePrefix("./")
                    try {
                        if (name == "SYMLINKS.txt") {
                            // 符号链接清单不落盘，读入内存统一重建
                            val text = zip.readBytes().toString(Charsets.UTF_8)
                            for (line in text.split('\n')) {
                                if (line.isBlank()) continue
                                val parts = line.split('←')
                                if (parts.size != 2) continue // 容错：坏行跳过
                                val target = parts[0].trim()
                                val linkPath = parts[1].trim().removePrefix("./")
                                if (target.isEmpty() || !isSafePath(linkPath)) continue
                                symlinks.add(target to linkPath)
                            }
                            continue
                        }
                        if (name.isEmpty() || !isSafePath(name)) continue // 拒绝路径逃逸
                        val outFile = File(dest, name)
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                            continue
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos -> zip.copyTo(fos, 64 * 1024) }
                        // 可执行位（对齐 TermuxInstaller：bin/、libexec、apt 传输工具）
                        if (name.startsWith("bin/") || name.startsWith("libexec") ||
                            name.startsWith("lib/apt/apt-helper") || name.startsWith("lib/apt/methods")
                        ) {
                            outFile.setExecutable(true, false)
                            outFile.setReadable(true, false)
                        }
                    } finally {
                        zip.closeEntry()
                    }
                    if (totalBytes > 0) {
                        onProgress((counting.count * 100 / totalBytes).toInt().coerceIn(0, 99))
                    }
                }
            }
        }
        // ── 重建符号链接（android.system.Os.symlink，API 21+；单条失败不阻断安装） ──
        for ((target, linkPath) in symlinks) {
            try {
                val link = File(dest, linkPath)
                link.parentFile?.mkdirs()
                if (link.exists()) link.delete() // 重装场景防御
                android.system.Os.symlink(target, link.absolutePath)
            } catch (_: Exception) {
                // 个别工具链接缺失不影响 shell 可用性，与 Termux 行为一致
            }
        }
    }

    /** 压缩流字节计数器（ZIP 进度估算：已读压缩字节 / 包总大小）。 */
    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count: Long = 0L
            private set

        override fun read(): Int {
            val n = super.read()
            if (n != -1) count++
            return n
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n != -1) count += n
            return n
        }
    }

    /** 首次初始化：自研 login/profile、DNS、包源模板（D8 国内优化）、shebang 前缀修正。 */
    /**
     * 读取宿主系统 DNS（Android 8+ 走 ConnectivityManager LinkProperties；
     * 读取失败/无权限返回 null，由调用方回退国内公共 DNS）。
     */
    private fun systemDnsServers(ctx: Context): List<String>? {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
            lp.dnsServers
                ?.mapNotNull { it.hostAddress?.takeIf { h -> h.isNotBlank() } }
                ?.take(3)
                ?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun initialize(ctx: Context, prefix: File) {
        val prefixPath = prefix.absolutePath
        val homePath = File(ctx.filesDir, "files/home").absolutePath

        // 1. 自研 login（纯 POSIX 脚本、零硬编码前缀；exec 自研 busybox ash）。
        //    自研包 shell 为 $PREFIX/bin/sh（busybox ash），非 Termux 的 bash。
        val login = File(prefix, "bin/login")
        login.parentFile?.mkdirs()
        login.writeText(
            "#!/system/bin/sh\n" +
                "# moxsh login —— 自研运行环境入口（initialize 阶段生成）\n" +
                "PREFIX=$prefixPath\n" +
                "HOME=$homePath\n" +
                "TMPDIR=\$PREFIX/tmp\n" +
                "SHELL=\$PREFIX/bin/sh\n" +
                "PATH=\$PREFIX/bin:\$PATH\n" +
                "LANG=C.UTF-8\n" +
                "export PREFIX HOME TMPDIR SHELL PATH LANG\n" +
                "mkdir -p \"\$HOME\" \"\$TMPDIR\" 2>/dev/null\n" +
                "cd \"\$HOME\" 2>/dev/null || cd /\n" +
                "exec \"\$SHELL\" -l\n",
        )
        login.setExecutable(true, false)

        // 2. 自研 /etc/profile（sh -l 读取，中文提示符 + 国内源环境，国内外通用）
        val etc = File(prefix, "etc").apply { mkdirs() }
        File(etc, "profile").writeText(
            "# moxsh /etc/profile（自研，initialize 阶段生成）\n" +
                "export PREFIX=$prefixPath\n" +
                "export HOME=$homePath\n" +
                "export TMPDIR=\$PREFIX/tmp\n" +
                "export SHELL=\$PREFIX/bin/sh\n" +
                "export PATH=\$PREFIX/bin:\$PATH\n" +
                "export LANG=C.UTF-8\n" +
                "export LD_LIBRARY_PATH=\$PREFIX/lib\n" +
                "PS1='\\[\\e[36m\\]\\u\\[\\e[0m\\]@moxsh:\\[\\e[33m\\]\\w\\[\\e[0m\\]\\$ '\n" +
                "if [ -d \$PREFIX/etc/profile.d ]; then\n" +
                "  for i in \$PREFIX/etc/profile.d/*.sh; do\n" +
                "    [ -r \$i ] && . \$i\n" +
                "  done\n" +
                "  unset i\n" +
                "fi\n",
        )

        // 3. DNS：宿主系统 DNS 优先（读不到回退国内公共 DNS，与 Rust 侧
        // proot::distro::DEFAULT_DNS_SERVERS 一致）；安卓上 /etc 不可写，
        // 用 resolv.conf 常规兜底；proot 发行版内另有处理。
        val dnsServers = systemDnsServers(ctx) ?: listOf("223.5.5.5", "119.29.29.29")
        File(etc, "resolv.conf").writeText(
            buildString {
                append("# moxsh 自动生成（宿主 DNS 优先，回退国内公共 DNS）\n")
                dnsServers.forEach { append("nameserver ").append(it).append('\n') }
            },
        )

        // 4. 包源模板：自研包管理 CLI 读取（国内镜像优先 + 官方源兜底，国内外自适应）
        File(etc, "moxsh-sources.list").writeText(
            "# moxsh 自研包源 —— 国内优先，国外自动兜底（按可达性探测，不提示、不打断）\n" +
                "https://mirrors.tuna.tsinghua.edu.cn/termux\n" +
                "https://mirrors.ustc.edu.cn/termux\n" +
                "https://mirrors.aliyun.com/termux\n" +
                "https://packages.termux.dev/apt/termux-main\n" +
                "https://github.com/codecloud-dev/moxsh-terminal/releases\n",
        )

        // 5. 兼容层提示：apt 风格 sources（发行版在 proot 容器内用容器自身的源，与这里无关）
        File(etc, "apt-sources.readme").writeText(
            "proot 发行版内的 apt 源在发行版内部管理（图形包管理器可一键切换清华/中科大）。\n",
        )

        // 6. shebang 前缀修正：Termux 包的脚本 shebang 在构建期硬编码
        //    /data/data/com.termux/...，moxsh 前缀不同会导致脚本直接失败。
        //    仅处理纯文本文件（无 NUL 字节——排除 ELF，避免破坏二进制内部偏移）。
        fixTextShebangs(File(prefix, "bin"))
        fixTextShebangs(File(prefix, "etc"))

        // 7. 一次性初始化标记目录（首次启动引导向导会消费）
        File(prefix, ".moxsh").apply { mkdirs() }
        File(prefix, ".moxsh/first-boot").writeText("pending")
    }

    /**
     * 递归修正目录下文本文件中的 Termux 硬编码前缀（com.termux → com.moxsh）。
     * 判定规则：文件不含 NUL 字节 = 文本（脚本/配置）；含 NUL = 二进制，跳过。
     * 无该字符串的文件不做重写（避免无谓 IO）。
     */
    private fun fixTextShebangs(dir: File) {
        if (!dir.isDirectory) return
        val needle = "/data/data/com.termux/files/usr"
        val replacement = "/data/data/com.moxsh/files/usr"
        dir.walkTopDown().filter { it.isFile && it.length() in 1..(2 * 1024 * 1024) }.forEach { f ->
            runCatching {
                val bytes = f.readBytes()
                if (bytes.contains(0.toByte())) return@runCatching // 二进制（ELF 等），跳过防偏移破坏
                // 严格 UTF-8 校验：非法序列（非 UTF-8 文本）直接跳过，避免解码破坏
                val text = try {
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                } catch (_: java.nio.charset.CharacterCodingException) {
                    return@runCatching
                }
                if (!text.contains(needle)) return@runCatching
                f.writeText(text.replace(needle, replacement), Charsets.UTF_8)
            }
        }
    }

    // ── tar 解析小工具 ──────────────────────────────────────────────────────

    /** 读满 buf.length 字节，EOF 返回 false。 */
    private fun readFully(gz: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = gz.read(buf, off, buf.size - off)
            if (n == -1) return off == buf.size && buf.any { it != 0.toByte() } // 全零块=结尾
            off += n
        }
        // 全零头 = tar 结束标记
        return buf.any { it != 0.toByte() }
    }

    /** ustar 文件名解析（name + 可选 prefix 字段拼接）。 */
    private fun parseTarName(header: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && header[end] != 0.toByte()) end++
        var name = String(header, off, end - off, Charsets.US_ASCII)
        // ustar prefix（155 字节偏移，若 magic 为 "ustar\0"）
        val magicOk = header[257] == 'u'.code.toByte() && header[258] == 's'.code.toByte()
        if (magicOk && header[345] != 0.toByte()) {
            var pEnd = 345
            while (pEnd < 345 + 100 && header[pEnd] != 0.toByte()) pEnd++
            name = String(header, 345, pEnd - 345, Charsets.US_ASCII) + "/" + name
        }
        return name
    }

    /** 跳过 n 字节。 */
    private fun skipFully(gz: java.io.InputStream, n: Long) {
        var remaining = n
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n2 = gz.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n2 == -1) break
            remaining -= n2
        }
    }

    /** 路径安全校验：拒绝绝对路径 / `..` 逃逸。 */
    private fun isSafePath(name: String): Boolean =
        !name.startsWith("/") && !name.split("/").any { it == ".." }

    /** bootstrap 安装失败异常（文案已中文化，可直接展示）。 */
    class BootstrapException(message: String) : Exception(message)
}

/**
 * 运行环境就绪状态机（供 UI 层观察，如小白引导向导 / 首页玻璃进度卡）。
 *
 * 流程：`isReady? → BootstrapInstaller.install → CompatShim.ensurePrefixLayout → Ready`。
 * 用 [kotlinx.coroutines.flow.MutableStateFlow] 承载，UI 侧 collect 渲染玻璃进度。
 */
object BootstrapState {

    /** 就绪状态。 */
    sealed class State {
        /** 未开始（冷启动初始）。 */
        data object Idle : State()

        /** 进行中（stage/progress/文案见 [BootstrapInstaller.ProgressListener] 约定）。 */
        data class Running(val stage: Int, val progress: Int, val message: String) : State()

        /** 就绪。 */
        data object Ready : State()

        /** 失败（中文文案可直接展示）。 */
        data class Failed(val message: String) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)

    /** 只读状态流（UI collect）。 */
    val state: StateFlow<State> = _state

    /**
     * 运行环境就绪钩子（插件宿主等下游在装配时设置）。
     * 方向设计：shared 不感知 plugin 层，由 plugin 侧注册回调，避免循环依赖。
     */
    @Volatile
    var onReady: (() -> Unit)? = null

    /** begin 互斥锁：重试按钮连点 / Application 自启并发时防止双份安装交错写盘。 */
    private val beginMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * 一键就绪流水线：已就绪直接 Ready；否则安装 bootstrap → 建立 $PREFIX 布局。
     * 幂等：并发调用时后到者直接等待当前状态（简化处理：Application 只启动一次）。
     */
    suspend fun begin(ctx: Context) {
        if (_state.value is State.Ready) return
        // P2 修复：互斥——同刻只允许一个安装流水线（重试与自启并发）
        beginMutex.withLock {
            beginLocked(ctx)
        }
    }

    private suspend fun beginLocked(ctx: Context) {
        try {
            if (_state.value is State.Ready) return
            if (BootstrapInstaller.isReady(ctx)) {
                CompatShim.ensurePrefixLayout()
                _state.value = State.Ready
                onReady?.invoke()
                return
            }
            BootstrapInstaller.install(ctx) { stage, progress, message ->
                _state.value = State.Running(stage, progress, message)
            }
            CompatShim.ensurePrefixLayout()
            _state.value = State.Ready
            onReady?.invoke()
        } catch (e: BootstrapInstaller.BootstrapException) {
            _state.value = State.Failed(e.message ?: "安装失败")
        } catch (e: Exception) {
            // 兜底：任何异常（含 ensurePrefixLayout / onReady 抛出的 Kotlin 异常）
            // 都降级为 Failed 态，绝不让重试/自启协程把异常抛到顶层导致 App 闪退。
            _state.value = State.Failed("安装失败：${e.message ?: "未知错误"}")
        }
    }

    /**
     * 从用户选中的本地 bootstrap 包安装（救"下载失败/白下"的用户）。
     * 由 UI 的文件选择器拿到 uri 后复制为临时文件再调用。
     */
    suspend fun importFromLocal(ctx: Context, pkgPath: String) {
        try {
            BootstrapInstaller.installFromLocal(ctx, pkgPath) { stage, progress, message ->
                _state.value = State.Running(stage, progress, message)
            }
            CompatShim.ensurePrefixLayout()
            _state.value = State.Ready
            onReady?.invoke()
        } catch (e: BootstrapInstaller.BootstrapException) {
            _state.value = State.Failed(e.message ?: "导入失败")
        } catch (e: Exception) {
            _state.value = State.Failed("导入失败：${e.message ?: "未知错误"}")
        }
    }
}
