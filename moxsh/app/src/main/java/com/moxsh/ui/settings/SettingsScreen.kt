package com.moxsh.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.auth.EmailBindingStore
import com.moxsh.auth.GitHubLogin
import com.moxsh.auth.MoxAccount
import com.moxsh.R
import androidx.compose.ui.res.stringResource
import com.moxsh.auth.SessionStore
import com.moxsh.auth.UserProfileStore
import com.moxsh.cloud.SyncClient
import com.moxsh.plugin.boot.BootGlassActivity
import com.moxsh.plugin.boot.BootKeepalive
import com.moxsh.shared.core.AccessibilityPrefs
import com.moxsh.shared.core.FontImport
import com.moxsh.shared.core.LayoutStore
import com.moxsh.shared.core.PaneState
import com.moxsh.shared.core.Strings
import com.moxsh.shared.core.ThemeBundle
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import com.moxsh.ui.widgets.GlassButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// 偏好持久化（SharedPreferences）
// 主界面（perfMode/字号/主题色）与设置页共用；apply() 异步落盘。
// ---------------------------------------------------------------------------
object MoxshPrefs {
    private const val FILE = "moxsh_prefs"
    private const val KEY_FONT_SIZE = "font_size_sp"
    private const val KEY_ACCENT = "accent_color"
    private const val KEY_REALTIME_BLUR = "realtime_blur"   // true=开实时模糊（性能模式关）
    private const val KEY_MIRROR = "apt_mirror"
    private const val KEY_CLOUD_SYNC = "cloud_sync_enabled"   // 命令云同步开关（云同步 MVP）
    private const val KEY_LOCALE = "ui_locale"                  // 中英切换（P2）
    private const val KEY_REDUCED_MOTION = "reduced_motion"     // 降动效（P2 无障碍）
    private const val KEY_HIGH_CONTRAST = "high_contrast"       // 高对比（P2 无障碍）
    private const val KEY_TALKBACK = "talkback_hints"           // TalkBack contentDescription 提示
    private const val KEY_FONT_PATH = "imported_font_path"      // 导入字体（P2）
    private const val KEY_THEME_JSON = "imported_theme_json"    // 配色 JSON（P2）

    const val DEFAULT_FONT_SIZE = 14f
    val DEFAULT_ACCENT = 0xFF7CF9E5.toInt() // toInt() 非编译期常量，故 val（object 内等价用法）

    // APT 镜像源候选（国内优化，见 docs/architecture.md §8）：
    //  - 清华 TUNA：mirrors.tuna.tsinghua.edu.cn/termux（教育网快且稳，默认）
    //  - 中科大 USTC：mirrors.ustc.edu.cn/termux（备选）
    //  - 官方：termux.org / packages.termux.dev（国内直连慢，仅兜底）
    const val MIRROR_TUNA = "清华 TUNA"
    const val MIRROR_USTC = "中科大 USTC"
    const val MIRROR_OFFICIAL = "官方源"
    val MIRRORS = listOf(MIRROR_TUNA, MIRROR_USTC, MIRROR_OFFICIAL)
    const val DEFAULT_MIRROR = MIRROR_TUNA

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 终端字号（sp）。 */
    fun fontSize(ctx: Context): Float = sp(ctx).getFloat(KEY_FONT_SIZE, DEFAULT_FONT_SIZE)
    fun setFontSize(ctx: Context, v: Float) { sp(ctx).edit().putFloat(KEY_FONT_SIZE, v).apply() }

    /** 主题色（ARGB Int）。 */
    fun accent(ctx: Context): Int = sp(ctx).getInt(KEY_ACCENT, DEFAULT_ACCENT)
    fun setAccent(ctx: Context, v: Int) { sp(ctx).edit().putInt(KEY_ACCENT, v).apply() }

    /** 玻璃实时模糊开关；null 表示用户从未选择（按 D8 设备性能自动）。 */
    fun realtimeBlur(ctx: Context): Boolean? {
        if (!sp(ctx).contains(KEY_REALTIME_BLUR)) return null
        return sp(ctx).getBoolean(KEY_REALTIME_BLUR, true)
    }
    fun setRealtimeBlur(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean(KEY_REALTIME_BLUR, v).apply() }

    /** APT 镜像源名称。 */
    fun mirror(ctx: Context): String = sp(ctx).getString(KEY_MIRROR, DEFAULT_MIRROR) ?: DEFAULT_MIRROR
    fun setMirror(ctx: Context, v: String) { sp(ctx).edit().putString(KEY_MIRROR, v).apply() }

    /** 命令云同步开关（默认关：隐私优先，用户显式开启后才捕获命令历史）。 */
    fun cloudSync(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_CLOUD_SYNC, false)
    fun setCloudSync(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean(KEY_CLOUD_SYNC, v).apply() }

    // ---- P2 无障碍 / 双语 / 外观导入 ----
    fun locale(ctx: Context): String = sp(ctx).getString(KEY_LOCALE, "zh") ?: "zh"
    fun setLocale(ctx: Context, v: String) { sp(ctx).edit().putString(KEY_LOCALE, v).apply() }
    fun reducedMotion(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_REDUCED_MOTION, false)
    fun setReducedMotion(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean(KEY_REDUCED_MOTION, v).apply() }
    fun highContrast(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_HIGH_CONTRAST, false)
    fun setHighContrast(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean(KEY_HIGH_CONTRAST, v).apply() }
    fun talkBackHints(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_TALKBACK, true)
    fun setTalkBackHints(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean(KEY_TALKBACK, v).apply() }
    fun importedFont(ctx: Context): String = sp(ctx).getString(KEY_FONT_PATH, "") ?: ""
    fun setImportedFont(ctx: Context, v: String) { sp(ctx).edit().putString(KEY_FONT_PATH, v).apply() }
    fun importedTheme(ctx: Context): String = sp(ctx).getString(KEY_THEME_JSON, "") ?: ""
    fun setImportedTheme(ctx: Context, v: String) { sp(ctx).edit().putString(KEY_THEME_JSON, v).apply() }
}

/**
 * 玻璃风格小圆按钮（设置页返回键 / 主界面设置入口共用，internal 限 app 模块内）。
 */
@Composable
internal fun GlassIconButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(GlassTokens.surfaceTint)
            .border(1.dp, GlassTokens.stroke, CircleShape)
            .clickable { onClick() }
            .semantics { contentDescription = text },
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = GlassTokens.onGlass)
    }
}

/**
 * moxsh 玻璃风格设置页。
 *
 * 全部选项经 [MoxshPrefs]（SharedPreferences）持久化，重启后恢复：
 *  - 终端字体大小（与终端双指捏合联动同一份偏好）
 *  - 主题色（极光青 / 星云紫 / 樱粉，注入 MoxshGlassTheme.primary）
 *  - 玻璃实时模糊开关（关闭即性能模式；D8：默认按 API31+ 设备能力自动）
 *  - APT 镜像源（清华 TUNA / 中科大 USTC / 官方；国内优化默认清华）
 *
 * 状态由调用方（MainActivity）持有并统一写盘，本页为纯受控 UI。
 */
@Composable
fun SettingsScreen(
    perfMode: Boolean,
    onPerfModeChange: (Boolean) -> Unit,
    fontSizeSp: Float,
    onFontSizeChange: (Float) -> Unit,
    accent: Int,
    onAccentChange: (Int) -> Unit,
    mirror: String,
    onMirrorChange: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** P0/P1/P2 真实入口：由 MainActivity 打开对应覆盖层。 */
    onOpenVault: () -> Unit = {},
    onOpenSsh: () -> Unit = {},
    onOpenPalette: () -> Unit = {},
    /** P2 折叠屏：设置页改动分栏状态后回传宿主立即生效。 */
    onPaneStateChange: (PaneState) -> Unit = {},
) {
    // P0/P1/P2 新入口所需的本地状态（均为真实持久化，不是空壳）
    val ctx = LocalContext.current
    var locale by remember { mutableStateOf(MoxshPrefs.locale(ctx)) }
    var reducedMotion by remember { mutableStateOf(MoxshPrefs.reducedMotion(ctx)) }
    var highContrast by remember { mutableStateOf(MoxshPrefs.highContrast(ctx)) }
    var talkBack by remember { mutableStateOf(MoxshPrefs.talkBackHints(ctx)) }
    var keepAlive by remember { mutableStateOf(BootKeepalive.enabled(ctx)) }
    val layoutStore = remember { LayoutStore(File(ctx.filesDir, "layout/pane.json")) }
    var paneState by remember { mutableStateOf(layoutStore.load()) }
    var fontPath by remember { mutableStateOf(MoxshPrefs.importedFont(ctx)) }
    var themeJson by remember { mutableStateOf(MoxshPrefs.importedTheme(ctx)) }
    var themeMessage by remember { mutableStateOf("") }

    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val header = ByteArray(4)
            val n = input.read(header)
            if (n == 4 && FontImport.sniff(header) != null) {
                val dir = File(ctx.filesDir, "fonts").apply { mkdirs() }
                val out = File(dir, "imported-${System.currentTimeMillis()}.ttf")
                ctx.contentResolver.openInputStream(uri)?.use { src -> out.outputStream().use { src.copyTo(it) } }
                MoxshPrefs.setImportedFont(ctx, out.absolutePath)
                fontPath = out.absolutePath
                Toast.makeText(ctx, "字体已导入并按魔数校验", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "不是 TTF/OTF 字体（按文件头校验）", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val themePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        val bundle = text?.let { ThemeBundle.fromJson(it) }
        if (bundle != null) {
            MoxshPrefs.setImportedTheme(ctx, bundle.toJson())
            themeJson = bundle.toJson()
            themeMessage = "已导入 ${bundle.colors.size} 个合法配色键"
        } else {
            themeMessage = "配色 JSON 无效（仅接受 #RRGGBB / #RRGGBBAA，白名单键）"
        }
    }

    Column(modifier.fillMaxSize().padding(12.dp)) {
        // 顶栏：返回 + 标题
        GlassSurface(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlassIconButton("←", onClick = onBack)
                Spacer(Modifier.width(10.dp))
                Text("设置", color = GlassTokens.onGlass, style = MaterialTheme.typography.titleMedium)
            }
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 字体大小 ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("终端字体大小（终端内双指捏合同样生效）", color = GlassTokens.onGlass)
                Slider(
                    value = fontSizeSp,
                    onValueChange = onFontSizeChange,
                    valueRange = 8f..32f,
                )
                Text("${fontSizeSp.roundToInt()} sp", color = GlassTokens.onGlassDim)
            }

            // ---- 主题色 ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("主题色", color = GlassTokens.onGlass)
                Spacer(Modifier.size(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    listOf(
                        0xFF7CF9E5.toInt() to "极光青",
                        0xFFB388FF.toInt() to "星云紫",
                        0xFFFF8FB1.toInt() to "樱粉",
                    ).forEach { (color, name) ->
                        val selected = accent == color
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(Color(color), CircleShape)
                                    .border(
                                        width = if (selected) 3.dp else 1.dp,
                                        color = if (selected) Color.White else GlassTokens.stroke,
                                        shape = CircleShape,
                                    )
                                    .clickable { onAccentChange(color) },
                            )
                            Spacer(Modifier.size(4.dp))
                            Text(
                                name,
                                color = if (selected) GlassTokens.onGlass else GlassTokens.onGlassDim,
                            )
                        }
                    }
                }
            }

            // ---- 玻璃实时模糊（性能模式） ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("玻璃实时模糊", color = GlassTokens.onGlass)
                        Text(
                            "关闭即性能模式：API31+ 停用 RenderEffect 实时模糊，" +
                                "低版本本就静态回退；低配设备建议关闭更流畅（D8）",
                            color = GlassTokens.onGlassDim,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    // Switch 语义用"开模糊"，与 perfMode（开性能）互补
                    Switch(checked = !perfMode, onCheckedChange = { onPerfModeChange(!it) })
                }
            }

            // ---- APT 镜像源 ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("APT 镜像源（国内优化）", color = GlassTokens.onGlass)
                Text(
                    "默认清华 TUNA：教育网快且稳；官方源国内直连慢，仅作兜底。" +
                        "选择后由 moxsh-change-repo 写入 sources.list",
                    color = GlassTokens.onGlassDim,
                )
                Spacer(Modifier.size(6.dp))
                MoxshPrefs.MIRRORS.forEach { name ->
                    val selected = mirror == name
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onMirrorChange(name) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (selected) GlassTokens.onGlass else GlassTokens.stroke,
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Box(
                                    Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(GlassTokens.onGlass, CircleShape),
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            name,
                            color = if (selected) GlassTokens.onGlass else GlassTokens.onGlassDim,
                        )
                    }
                }
            }

            // ---- 账号与云同步（GitHub / 邮箱账号登录 + 命令历史云同步 MVP）----
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            var loggedIn by remember { mutableStateOf(MoxAccount.isLoggedIn(context)) }
            var cloudOn by remember { mutableStateOf(MoxshPrefs.cloudSync(context)) }
            var syncMsg by remember { mutableStateOf("未同步") }
            var syncing by remember { mutableStateOf(false) }

            // 登录态可能因 LoginActivity 刚完成而变化：回到本页时刷新
            LaunchedEffect(Unit) { loggedIn = MoxAccount.isLoggedIn(context) }

            GlassSurface(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("账号", color = GlassTokens.onGlass)
                        Text(
                            if (loggedIn) {
                                stringResource(R.string.mox_account_logged_in, MoxAccount.label(context) ?: "")
                            } else {
                                stringResource(R.string.mox_account_logged_out)
                            },
                            color = GlassTokens.onGlassDim,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    if (loggedIn) {
                        GlassIconButton("退出") {
                            // 同时清除 GitHub 与邮箱会话；邮箱注册凭据(EmailBindingStore)保留，可重新登录
                            MoxAccount.logout(context)
                            MoxshPrefs.setCloudSync(context, false)
                            loggedIn = false
                            cloudOn = false
                        }
                        Spacer(Modifier.width(8.dp))
                        if (MoxAccount.type(context) == MoxAccount.Type.GITHUB) {
                            Text(
                                "在 GitHub 撤销授权",
                                color = GlassTokens.onGlassDim,
                                modifier = Modifier.clickable {
                                    GitHubLogin.openUrl(context, GitHubLogin.revokeManagementUrl())
                                },
                            )
                        }
                    } else {
                        GlassIconButton("登录") { GitHubLogin.startLogin(context) }
                    }
                }

                Spacer(Modifier.size(10.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("命令云同步", color = GlassTokens.onGlass)
                        Text(
                            "把终端命令历史同步到你的账号。开启后新输入的命令会加密上传；需先登录。",
                            color = GlassTokens.onGlassDim,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = cloudOn,
                        // 未登录时强制走登录，不允许直接开
                        enabled = loggedIn,
                        onCheckedChange = {
                            cloudOn = it
                            MoxshPrefs.setCloudSync(context, it)
                        },
                    )
                }

                Spacer(Modifier.size(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        syncMsg,
                        color = GlassTokens.onGlassDim,
                        modifier = Modifier.weight(1f),
                    )
                    GlassIconButton("同步") {
                        if (!syncing) {
                            syncing = true
                            syncMsg = "同步中…"
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { SyncClient.syncNow(context) }
                                syncing = false
                                syncMsg = when (r) {
                                    is SyncClient.SyncResult.Ok ->
                                        "同步成功：上传 ${r.pushed} 条，拉回 ${r.pulled} 条"
                                    is SyncClient.SyncResult.Error -> "同步失败：${r.message}"
                                }
                            }
                        }
                    }
                }
            }

            // ---- P0/P1/P2 真实入口：保险箱 / SSH / 命令面板 / 开机自启与保活 ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("核心能力入口", color = GlassTokens.onGlass)
                Text(
                    Strings.get("palette", locale) + "：全局快捷键 Ctrl+K 或此按钮打开；" +
                        Strings.get("settings", locale) + "里的各入口均可直接点击。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton("凭据保险箱") { onOpenVault() }
                    GlassButton("SSH 主机") { onOpenSsh() }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton(Strings.get("palette", locale)) { onOpenPalette() }
                    GlassButton("开机自启 / 保活") {
                        ctx.startActivity(Intent(ctx, BootGlassActivity::class.java))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("会话保活开关", color = GlassTokens.onGlass)
                        Text("关闭立即停止前台保活服务，重启后保持关闭。", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                    }
                    Switch(
                        checked = keepAlive,
                        onCheckedChange = { keepAlive = it; BootKeepalive.setEnabled(ctx, it) },
                        modifier = Modifier.semantics { contentDescription = "会话保活开关" },
                    )
                }
            }

            // ---- P2 折叠屏 / 分栏（AdaptiveAppearance 状态机） ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("大屏 / 折叠屏分栏", color = GlassTokens.onGlass)
                Text(
                    "折叠时退化为单栏但记住副会话；展开后恢复分栏与比例，会话分配不丢。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用分栏", color = GlassTokens.onGlassDim, modifier = Modifier.weight(1f))
                    Switch(
                        checked = paneState.split,
                        onCheckedChange = {
                            val next = paneState.copy(split = it)
                            paneState = next
                            layoutStore.save(next)
                            onPaneStateChange(next)
                        },
                        modifier = Modifier.semantics { contentDescription = "分栏开关" },
                    )
                }
                Text("副窗比例：${(paneState.ratio * 100).roundToInt()}%", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                Slider(
                    value = paneState.ratio,
                    onValueChange = {
                        val next = paneState.copy(ratio = it.coerceIn(0.1f, 0.9f))
                        paneState = next
                        layoutStore.save(next)
                        onPaneStateChange(next)
                    },
                    valueRange = 0.1f..0.9f,
                )
            }

            // ---- P2 字体导入 / 配色 JSON 导入导出 ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("字体与配色", color = GlassTokens.onGlass)
                Text("按文件头魔数识别 TTF/OTF，不信任扩展名。", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (fontPath.isBlank()) "未导入字体" else "已导入：${File(fontPath).name}",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton("导入字体") { fontPicker.launch(arrayOf("*/*")) }
                    GlassButton("导入配色") { themePicker.launch(arrayOf("application/json", "text/plain", "*/*")) }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (themeMessage.isNotBlank()) themeMessage
                    else if (themeJson.isBlank()) "未导入配色 JSON" else "已保存配色：${themeJson.length} 字符",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton("导出配色") {
                        val out = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "moxsh-theme.json")
                        out.parentFile?.mkdirs()
                        val json = themeJson.ifBlank { ThemeBundle(emptyMap()).toJson() }
                        out.writeText(json)
                        themeMessage = "已导出：${out.absolutePath}"
                        Toast.makeText(ctx, "配色 JSON 已导出", Toast.LENGTH_SHORT).show()
                    }
                    GlassButton("应用配色") {
                        val colors = ThemeBundle.fromJson(themeJson)?.colors
                        val cursor = colors?.get("cursor")
                        val argb = cursor?.removePrefix("#")?.toLongOrNull(16)
                        if (argb != null) {
                            onAccentChange((0xFF000000L or argb).toInt())
                            themeMessage = "已应用 cursor 色为主题色"
                        } else {
                            themeMessage = "请先导入含合法 cursor 色的配色"
                        }
                    }
                }
            }

            // ---- P2 无障碍与双语（AccessibilityPrefs / Strings） ----
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("无障碍与语言", color = GlassTokens.onGlass)
                Text(
                    "TalkBack 提示会让关键控件带 contentDescription；降动效/高对比影响玻璃与动画偏好。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                listOf(
                    Triple("TalkBack 提示", talkBack) { v: Boolean -> talkBack = v; MoxshPrefs.setTalkBackHints(ctx, v) },
                    Triple("降动效", reducedMotion) { v: Boolean -> reducedMotion = v; MoxshPrefs.setReducedMotion(ctx, v) },
                    Triple("高对比", highContrast) { v: Boolean -> highContrast = v; MoxshPrefs.setHighContrast(ctx, v) },
                ).forEach { (label, checked, onChange) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, color = GlassTokens.onGlass, modifier = Modifier.weight(1f))
                        Switch(
                            checked = checked,
                            onCheckedChange = onChange,
                            modifier = Modifier.semantics { contentDescription = label },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("界面语言", color = GlassTokens.onGlass)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("zh" to "中文", "en" to "English").forEach { (code, label) ->
                        GlassButton(label, filled = locale == code) {
                            locale = code
                            MoxshPrefs.setLocale(ctx, code)
                            val l = Locale(if (code == "en") "en" else "zh")
                            Locale.setDefault(l)
                            val cfg = Configuration(ctx.resources.configuration).apply { setLocale(l) }
                            ctx.resources.updateConfiguration(cfg, ctx.resources.displayMetrics)
                            findActivity(ctx)?.recreate()
                        }
                    }
                }
                Text(
                    "当前：${Strings.get("sessions", locale)} / ${Strings.get("disconnect", locale)}",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
            }
        }
    }
}

/** 从 Context 找到宿主 Activity：语言切换后需要 recreate 才能让 Android 资源重新加载。 */
private fun findActivity(ctx: Context): Activity? {
    var c = ctx
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}
