package com.moxsh.plugin.ai

/**
 * 离线知识包（full3「离线知识包」建议落地）。
 *
 * 目标：把 tldr 命令速查、常见报错解码、MoX 自身文档摘要**打进 APK 内置语料**，
 * 无网也能查；同一份语料还能喂给内置 AI 做本地检索（RAG），省 token。
 *
 * 设计约束（贴单人维护 + 零依赖）：
 *  - 纯 Kotlin 标准库实现，不依赖 Android / 三方库，可单文件编译、可单测；
 *  - 语料内嵌为常量表（随版本升级增补），不联网、不落盘、无隐私面；
 *  - 检索用轻量打分（词命中 + 短语加权 + 字段权重），确定性排序，不引向量库；
 *  - [asRetrievalContext] 把命中条目拼成可直接塞进 system prompt 的中文上下文，
 *    供 [SkillSystem] 的 linux-helper 技能做本地增强。
 *
 * 用法：
 * ```
 * val hits = OfflineKnowledge.search("permission denied", limit = 3)
 * val ctx  = OfflineKnowledge.asRetrievalContext("apt 权限不够")
 * ```
 */
object OfflineKnowledge {

    /** 一条知识条目：关键词用于检索，summary 是一句话结论，detail 是可展开正文。 */
    data class Entry(
        val id: String,
        val title: String,
        val keywords: List<String>,
        val summary: String,
        val detail: String,
        /** 分类：cmd（命令速查） / error（报错解码） / guide（MoX 用法）。 */
        val category: String,
    )

    /** 内嵌语料。按分类分组，纯静态，启动时一次构建索引。 */
    private val ENTRIES: List<Entry> = buildList {
        // ---- tldr 风格命令速查 -------------------------------------------
        add(
            Entry(
                id = "cmd.ls",
                title = "ls · 列出目录",
                keywords = listOf("ls", "列目录", "查看文件", "list"),
                summary = "列出当前目录的文件和文件夹。",
                detail = """
                    ls          列出当前目录（不显示隐藏文件）
                    ls -l       长格式：权限 / 属主 / 大小 / 时间
                    ls -a       含隐藏文件（以 . 开头的）
                    ls -lh      人类可读大小（K/M/G）
                    ls -lt      按修改时间排序（最新在前）
                    组合示例：ls -lah
                """.trimIndent(),
                category = "cmd",
            )
        )
        add(
            Entry(
                id = "cmd.cd",
                title = "cd · 切换目录",
                keywords = listOf("cd", "切换目录", "进入目录", "change directory"),
                summary = "切换到指定目录。",
                detail = """
                    cd /etc       进入绝对路径 /etc
                    cd ..         回到上一级
                    cd ~          回到家目录
                    cd -          回到上一个所在的目录
                """.trimIndent(),
                category = "cmd",
            )
        )
        add(
            Entry(
                id = "cmd.grep",
                title = "grep · 文本搜索",
                keywords = listOf("grep", "搜索", "查找文本", "过滤"),
                summary = "在文件或输出里按模式查找行。",
                detail = """
                    grep "err" log.txt       找出含 err 的行
                    grep -i "err" log.txt    忽略大小写
                    grep -r "todo" ./src     递归搜索目录
                    grep -v "skip" f.txt     反向：不含 skip 的行
                    常与管道配合：cat log | grep error
                """.trimIndent(),
                category = "cmd",
            )
        )
        add(
            Entry(
                id = "cmd.chmod",
                title = "chmod · 改权限",
                keywords = listOf("chmod", "权限", "可执行", "permission"),
                summary = "修改文件的读/写/执行权限。",
                detail = """
                    chmod +x script.sh    给脚本加执行权限
                    chmod 755 file        属主 rwx，其他人 rx（最常用）
                    chmod 644 file        属主 rw，其他人只读（普通文件）
                    权限数字：r=4 w=2 x=1，三位分别是属主/组/其他人
                """.trimIndent(),
                category = "cmd",
            )
        )
        add(
            Entry(
                id = "cmd.tar",
                title = "tar · 打包压缩",
                keywords = listOf("tar", "解压", "压缩", "打包", "extract"),
                summary = "打包/解包 .tar / .tar.gz 归档。",
                detail = """
                    tar -xf file.tar         解包 tar
                    tar -xzf file.tar.gz     解包 gzip 压缩的 tar
                    tar -xJf file.tar.xz     解包 xz 压缩的 tar
                    tar -czf out.tar.gz dir/ 把 dir 打包并 gzip 压缩
                    记忆：x=解包 c=打包 z=gzip J=xz f=指定文件
                """.trimIndent(),
                category = "cmd",
            )
        )
        add(
            Entry(
                id = "cmd.ps",
                title = "ps · 查看进程",
                keywords = listOf("ps", "进程", "查看进程", "process"),
                summary = "查看当前运行的进程。",
                detail = """
                    ps            查看当前终端的进程
                    ps -ef        查看全部进程（完整格式）
                    ps aux | grep nginx   找出 nginx 相关进程
                    配合 kill PID 结束进程；kill -9 PID 强制结束
                """.trimIndent(),
                category = "cmd",
            )
        )
        // ---- 常见报错解码 -----------------------------------------------
        add(
            Entry(
                id = "error.permission",
                title = "Permission denied · 权限不足",
                keywords = listOf("permission denied", "权限", "拒绝", "sudo", "chmod"),
                summary = "当前用户没有操作该文件的权限。",
                detail = """
                    原因：文件属主/权限不对，或需要 root。
                    解决：
                    1) 临时提权：在命令前加 sudo（如 sudo apt update）
                    2) 脚本没执行权限：chmod +x ./script.sh
                    3) 文件属主不对：sudo chown 用户名 文件
                    注意：不要对不信任的脚本随便 sudo。
                """.trimIndent(),
                category = "error",
            )
        )
        add(
            Entry(
                id = "error.notfound",
                title = "command not found · 命令不存在",
                keywords = listOf("command not found", "找不到命令", "不存在", "not found"),
                summary = "系统找不到这条命令：可能拼错、没装、或不在 PATH。",
                detail = """
                    原因：拼写错误 / 软件未安装 / 命令不在 PATH。
                    解决：
                    1) 检查拼写：which 命令名
                    2) 安装软件：apt install 包名（Debian/Ubuntu）或 apk add（Alpine）
                    3) 自定义脚本要放到 PATH 目录或用 ./脚本名
                """.trimIndent(),
                category = "error",
            )
        )
        add(
            Entry(
                id = "error.no_space",
                title = "No space left on device · 磁盘满了",
                keywords = listOf("no space", "磁盘满", "空间不足", "disk"),
                summary = "设备存储空间用尽，无法写入。",
                detail = """
                    诊断：df -h         查看各分区使用率
                          du -sh *      找出当前目录占空间最大的项
                    解决：清理缓存（apt clean）、删大文件、或扩容。
                    inode 满也会报此错：df -i 检查。
                """.trimIndent(),
                category = "error",
            )
        )
        add(
            Entry(
                id = "error.connection",
                title = "Connection refused / timed out · 网络连不上",
                keywords = listOf("connection refused", "超时", "网络", "timed out", "dns"),
                summary = "连接被拒绝或超时：服务没起来、端口不对、或被网络拦截。",
                detail = """
                    诊断：ping 域名            测连通性
                          curl -v 地址          看连接细节
                          ss -ltnp             看本地监听端口
                    解决：确认服务已启动、端口正确；手机切网络/换 DNS。
                """.trimIndent(),
                category = "error",
            )
        )
        // ---- MoX 自身用法 ----------------------------------------------
        add(
            Entry(
                id = "guide.mox.distro",
                title = "MoX · 安装发行版",
                keywords = listOf("mox", "发行版", "ubuntu", "debian", "安装系统", "distro"),
                summary = "在 MoX 里用图形向导装一个 Linux 发行版。",
                detail = """
                    入口：主界面 → 图形化管理 → 发行版管理 → 安装。
                    选 Ubuntu / Debian / Kali / Alpine，按提示下载 rootfs。
                    装好后 launch 即可进入；可用 mox-proot 命令行管理。
                """.trimIndent(),
                category = "guide",
            )
        )
        add(
            Entry(
                id = "guide.mox.extra_keys",
                title = "MoX · 扩展键位行",
                keywords = listOf("mox", "键位", "extra keys", "快捷键", "输入"),
                summary = "用底部玻璃键位栏输入 Tab/Ctrl/方向键等。",
                detail = """
                    底部 ExtraKeys 提供常用控制键；Ctrl/Alt 是「下一次生效」的修饰态。
                    双指捏合调字号，单指上下滑查看历史输出。
                """.trimIndent(),
                category = "guide",
            )
        )
    }

    /** 按 id 建索引，检索时避免重复线性扫描字段。 */
    private val byId: Map<String, Entry> = ENTRIES.associateBy { it.id }

    /** 把所有可检索文本（标题 + 关键词 + 摘要 + 正文）切成小写词集。 */
    private val tokens: Map<String, Set<String>> = ENTRIES.associate { e ->
        e.id to (listOf(e.title, e.summary, e.detail) + e.keywords)
            .joinToString(" ")
            .lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .toSet()
    }

    /** 全部条目（供 UI 列表展示 / AI 全量语料）。返回只读快照。 */
    fun all(): List<Entry> = ENTRIES.toList()

    /** 按 id 取条目。 */
    fun get(id: String): Entry? = byId[id]

    /**
     * 检索：对查询分词后按命中打分，确定性排序。
     *
     * 打分规则（简单但实用）：
     *  - 关键词整串命中 query 子串：+6（最可信的人工标注信号）
     *  - 标题词命中：+3；正文词命中：+1
     *  - 命中多个不同词有叠加，但每词只计一次（避免长文刷分）
     *
     * @param query 用户输入（命令、报错片段或自然语言）。
     * @param limit 最多返回条数。
     * @param category 可选分类过滤（"cmd" / "error" / "guide"）；null=不过滤。
     */
    fun search(query: String, limit: Int = 5, category: String? = null): List<Entry> {
        val q = query.trim().lowercase()
        if (q.isEmpty() || limit <= 0) return emptyList()
        val qTokens = q.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
        if (qTokens.isEmpty() && q.length < 2) return emptyList()

        val scored = ENTRIES.asSequence()
            .filter { category == null || it.category == category }
            .mapNotNull { e ->
                var score = 0
                // 关键词整串：query 含关键词，或关键词含 query（短语级强信号）
                for (kw in e.keywords) {
                    val k = kw.lowercase()
                    if (q.contains(k) || (q.length >= 3 && k.contains(q))) score += 6
                }
                // 标题命中权重高于正文
                val titleTokens = (listOf(e.title) + e.keywords)
                    .joinToString(" ").lowercase()
                    .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
                for (t in qTokens) {
                    if (t in titleTokens) score += 3
                    else if (tokens[e.id]?.contains(t) == true) score += 1
                }
                if (score == 0) null else score to e
            }
            .sortedWith(compareByDescending<Pair<Int, Entry>> { it.first }.thenBy { it.second.id })
            .take(limit)
            .map { it.second }
            .toList()
        return scored
    }

    /**
     * 把命中条目拼成可直接塞进 system prompt 的本地检索上下文（RAG 语料）。
     * 每条带「来源」标记，明确告诉模型这是本地离线知识，避免幻觉出网上的内容。
     *
     * @param query 用户问题。
     * @param limit 最多引用条数（控制 token）。
     * @return 可拼接的中文上下文；无命中返回空串（调用方据此决定是否跳过增强）。
     */
    fun asRetrievalContext(query: String, limit: Int = 3): String {
        val hits = search(query, limit = limit)
        if (hits.isEmpty()) return ""
        return buildString {
            appendLine("【本地离线知识·仅供参考，不足处按你的通用知识补充】")
            hits.forEachIndexed { i, e ->
                appendLine("[${i + 1}] ${e.title}")
                appendLine(e.detail)
                appendLine()
            }
            appendLine("以上为 APK 内置语料，无需联网即可获得。")
        }.toString()
    }
}
