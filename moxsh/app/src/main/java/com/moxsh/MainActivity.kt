package com.moxsh

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key as composableKey
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.auth.LoginActivity
import com.moxsh.plugin.distro.DistroManagerScreen
import com.moxsh.plugin.store.StoreScreen
import com.moxsh.shared.BootstrapState
import com.moxsh.shared.ExecutionEngine
import com.moxsh.shared.core.LayoutStore
import com.moxsh.shared.core.PaneState
import com.moxsh.shared.core.SessionRegistry
import com.moxsh.shared.core.SshHost
import com.moxsh.ui.ai.AiPanel
import com.moxsh.ui.component.GlassBackdrop
import com.moxsh.ui.component.GlassBottomBar
import com.moxsh.ui.component.ExtraKey
import com.moxsh.ui.component.GlassFAB
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import com.moxsh.ui.control.ControlCenter
import com.moxsh.ui.containers.CategoryHub
import com.moxsh.ui.containers.PackageManagerScreen
import com.moxsh.ui.containers.ResourceMonitorScreen
import com.moxsh.ui.nav.MoxshBottomNav
import com.moxsh.ui.nav.MoxshPage
import com.moxsh.ui.onboarding.OnboardingWizard
import com.moxsh.ui.palette.PaletteOverlay
import com.moxsh.ui.ssh.SshHostsScreen
import com.moxsh.ui.session.MoxSession
import com.moxsh.ui.session.SessionDrawer
import com.moxsh.ui.session.SessionEnv
import com.moxsh.ui.settings.GlassIconButton
import com.moxsh.ui.settings.MoxshPrefs
import com.moxsh.ui.settings.SettingsScreen
import com.moxsh.ui.settings.VaultScreen
import com.moxsh.ui.terminal.CastReplay
import com.moxsh.ui.terminal.CastReplayDialog
import com.moxsh.ui.terminal.ExtraKeysEditorDialog
import com.moxsh.ui.terminal.ExtraKeysPrefs
import com.moxsh.ui.terminal.TerminalScreen
import com.moxsh.ui.terminal.sendToSession
import com.moxsh.ui.theme.MoxshGlassTheme
import kotlinx.coroutines.launch
import java.io.File

/**
 * 主界面根：全应用液态玻璃外壳 + 真实终端 + 三页导航 + 会话抽屉 + 控制中心 + AI 面板。
 *
 * 结构（与官网在线体验原型 1:1 对齐）：
 * ```
 * Box {
 *   GlassBackdrop(...)                       // 玻璃背景层（按性能/设置决定是否实时模糊）
 *   when(page) {
 *     TERMINAL -> 终端页（顶栏☰抽屉 / 终端 / ExtraKeys / ＋）
 *     CATALOG  -> 分类页（小白专区四件套 + 更多分类 -> 发行版/包管理/资源监控/向导）
 *     SETTINGS -> 设置页
 *   }
 *   会话抽屉（☰）/ 控制中心（V·音量键）/ AI 面板（U）/ 新手引导  —— 覆盖层
 *   MoxshBottomNav(终端 / 分类 / 设置)        // 设置带 AI 角标
 * }
 * ```
 *
 * 会话生命周期归 MainActivity 持有：createSession(80x24) 后由 TerminalScreen
 * 按真实布局 resize；泵由这里启动（frameTick 驱动重绘）。退出 Activity 不销毁
 * 会话——由 MoxshSessionService 前台保活兜底泵续命（后台输出不丢）。
 */
@Composable
fun MoxshRoot() {
    val context = LocalContext.current

    // ---- 持久化偏好（SharedPreferences，设置页与这里共用） ----
    var accent by remember { mutableIntStateOf(MoxshPrefs.accent(context)) }
    var fontSizeSp by remember { mutableFloatStateOf(MoxshPrefs.fontSize(context)) }
    var mirror by remember { mutableStateOf(MoxshPrefs.mirror(context)) }

    var perfMode by remember {
        val autoBlur = Build.VERSION.SDK_INT >= 31
        val userChoice = MoxshPrefs.realtimeBlur(context)
        mutableStateOf(userChoice?.let { !it } ?: !autoBlur)
    }
    var darkTheme by remember { mutableStateOf(true) }

    // ---- P0/P1/P2 新入口状态 ----
    var showPalette by remember { mutableStateOf(false) }
    var showSsh by remember { mutableStateOf(false) }
    var showVault by remember { mutableStateOf(false) }
    // SSH 主机 id → 真实 PTY 会话 id（断连与列表状态用）
    var sshConnected by remember { mutableStateOf(emptyMap<String, Long>()) }
    // P1 多会话元数据注册表（命名/分组/断线恢复）
    val sessionRegistry = remember { SessionRegistry() }
    var registryTick by remember { mutableIntStateOf(0) }
    var groupFilter by remember { mutableStateOf<String?>(null) }
    // P2 折叠屏/分栏状态（AdaptiveAppearance 状态机）
    val layoutStore = remember { LayoutStore(File(context.filesDir, "layout/pane.json")) }
    var paneState by remember { mutableStateOf(layoutStore.load()) }
    val folded = context.resources.configuration.smallestScreenWidthDp < 600

    LaunchedEffect(fontSizeSp) { MoxshPrefs.setFontSize(context, fontSizeSp) }
    LaunchedEffect(accent) { MoxshPrefs.setAccent(context, accent) }
    LaunchedEffect(perfMode) { MoxshPrefs.setRealtimeBlur(context, !perfMode) }
    LaunchedEffect(mirror) { MoxshPrefs.setMirror(context, mirror) }

    MoxshGlassTheme(accent = Color(accent), darkTheme = darkTheme) {
        // ---- 导航与覆盖层状态 ----
        var page by remember { mutableStateOf(MoxshPage.TERMINAL) }
        var showDrawer by remember { mutableStateOf(false) }
        var showControl by remember { mutableStateOf(false) }
        var showAi by remember { mutableStateOf(false) }
        var showWizard by remember { mutableStateOf(false) }
        var aiBadge by remember { mutableStateOf(true) }
        // 分类页子导航栈：hub | distro | pkgs | monitor
        var catalogTop by remember { mutableStateOf("hub") }
        // 插件面板覆盖层开关（终端页顶栏 ✦ 打开，未归入三页导航）
        var showPluginsTemp by remember { mutableStateOf(false) }

        // ---- 多会话（富模型：名称 / 环境 / cwd / 退出码） ----
        var sessions by remember { mutableStateOf(listOf<MoxSession>()) }
        var activeId by remember { mutableLongStateOf(-1L) }
        var frameTick by remember { mutableLongStateOf(0L) }
        var ctrlActive by remember { mutableStateOf(false) }
        var altActive by remember { mutableStateOf(false) }
        // 分屏（full1:759）：两个独立 PTY 会话并排/上下，标签页切换复用已有会话列表。
        var splitPanes by remember { mutableStateOf(false) }
        var splitVertical by remember { mutableStateOf(false) }
        var secondaryId by remember { mutableLongStateOf(-1L) }
        // 可自定义扩展键位（长按 / 横滑宏）
        var extraKeys by remember { mutableStateOf<List<ExtraKey>>(ExtraKeysPrefs.load(context)) }
        var showKeyEditor by remember { mutableStateOf(false) }
        // asciinema 录制 / 回放（full3:201），存应用外部文档目录方便导出。
        val castDir = remember {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "casts").apply { mkdirs() }
        }
        var recording by remember { mutableStateOf(false) }
        var currentCastPath by remember { mutableStateOf<String?>(null) }
        var showReplay by remember { mutableStateOf(false) }
        val replayScope = rememberCoroutineScope()

        /** 新建会话：先按 80x24 打开 PTY，TerminalScreen 布局完成后按真实网格 resize。 */
        fun newSession(
            name: String = "本地终端",
            env: SessionEnv = SessionEnv.NORMAL,
            cwd: String = "~",
            cmd: String? = null,
        ) {
            val command = cmd ?: ExecutionEngine.DEFAULT_SHELL
            val id = ExecutionEngine.createSession(command = command, cols = 80, rows = 24)
            if (id <= 0L) return
            sessions = sessions + MoxSession(id, name, env, cwd)
            activeId = id
            MoxshSessionService.uiOwnedSessions.add(id)
            ExecutionEngine.startPump(id) { frameTick++ }
            // P1：登记会话元数据，供抽屉命名/分组/断线恢复使用
            sessionRegistry.register(id, name, group = if (env == SessionEnv.CONTAINER) "容器" else "", command = command)
            registryTick++
        }

        /** 断线恢复：用登记过的命令重建会话，保留原分组与历史。 */
        fun reconnectSession(id: Long) {
            val meta = sessionRegistry.get(id) ?: return
            sessionRegistry.appendLine(id, "[${
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            }] 断线恢复")
            val old = sessions.firstOrNull { it.id == id }
            val newId = ExecutionEngine.createSession(command = meta.command, cols = 80, rows = 24)
            if (newId <= 0L) return
            sessionRegistry.register(newId, meta.name, meta.group, meta.command)
            sessions = sessions.filterNot { it.id == id } +
                MoxSession(newId, meta.name, old?.env ?: SessionEnv.NORMAL, old?.cwd ?: "~")
            MoxshSessionService.uiOwnedSessions.remove(id)
            MoxshSessionService.uiOwnedSessions.add(newId)
            ExecutionEngine.destroySession(id)
            ExecutionEngine.startPump(newId) { frameTick++ }
            activeId = newId
            registryTick++
        }

        /** SSH 连接：用 SshHostsScreen 构造好的真实 ssh 命令开 PTY 会话。 */
        fun connectSsh(host: SshHost, command: String) {
            val id = ExecutionEngine.createSession(command = command, cols = 80, rows = 24)
            if (id <= 0L) return
            val name = "SSH ${host.alias.ifBlank { host.hostname }}"
            sessions = sessions + MoxSession(id, name, SessionEnv.NORMAL, host.hostname)
            activeId = id
            MoxshSessionService.uiOwnedSessions.add(id)
            ExecutionEngine.startPump(id) { frameTick++ }
            sshConnected = sshConnected + (host.id to id)
            sessionRegistry.register(id, name, group = "SSH", command = command)
            registryTick++
            showSsh = false
            page = MoxshPage.TERMINAL
        }

        /** 关闭会话：停泵 + 销毁 PTY，并切到相邻会话。 */
        fun closeSession(id: Long) {
            if (recording && id == activeId) {
                ExecutionEngine.stopCast(id)
                recording = false
            }
            ExecutionEngine.stopPump(id)
            ExecutionEngine.destroySession(id)
            MoxshSessionService.uiOwnedSessions.remove(id)
            val next = sessions.filterNot { it.id == id }
            sessions = next
            if (id == secondaryId) {
                secondaryId = next.firstOrNull { it.id != activeId }?.id ?: -1L
                if (secondaryId < 0L) splitPanes = false
            }
            activeId = when {
                next.isEmpty() -> -1L
                next.any { it.id == activeId } -> activeId
                else -> next.first().id
            }
            ExecutionEngine.activeSessionId = activeId
            sessionRegistry.remove(id)
            sshConnected = sshConnected.filterValues { it != id }
            registryTick++
        }

        fun disconnectSsh(hostId: String) {
            sshConnected[hostId]?.let { id -> closeSession(id) }
            sshConnected = sshConnected - hostId
        }

        fun switchSession(id: Long) {
            // 分屏时点副窗标签 = 交换两窗，避免两个 pane 指向同一会话。
            if (splitPanes && id == secondaryId && activeId != secondaryId) {
                secondaryId = activeId
                activeId = id
            } else {
                activeId = id
            }
            ExecutionEngine.activeSessionId = activeId
        }

        fun toggleSplit() {
            if (splitPanes) {
                splitPanes = false
                secondaryId = -1L
                paneState = paneState.copy(split = false, secondaryId = -1L)
                layoutStore.save(paneState)
                return
            }
            val primary = activeId
            val other = sessions.firstOrNull { it.id != primary }
            if (other != null) {
                secondaryId = other.id
            } else {
                // 只有一个会话时自动开一个作为副窗，保持“一键分屏”语义。
                newSession("分屏 ${sessions.size + 1}")
                secondaryId = activeId
                activeId = primary
                ExecutionEngine.activeSessionId = primary
            }
            splitPanes = true
            paneState = paneState.copy(split = true, secondaryId = secondaryId)
            layoutStore.save(paneState)
        }

        fun renameSession(id: Long, name: String) {
            sessions = sessions.map { if (it.id == id) it.copy(name = name) else it }
            sessionRegistry.rename(id, name)
            registryTick++
        }

        fun moveSessionGroup(id: Long, group: String) {
            sessionRegistry.moveToGroup(id, group)
            registryTick++
        }

        // 设置页改动分栏状态后同步给终端页；小屏折叠时 LayoutStore 状态机退化为单栏
        LaunchedEffect(paneState, folded) {
            splitPanes = layoutStore.onFoldChanged(paneState, folded).split
        }

        fun toggleRecord() {
            val id = activeId
            if (id <= 0L) return
            if (recording) {
                ExecutionEngine.stopCast(id)
                recording = false
                Toast.makeText(context, "录制已保存：$currentCastPath", Toast.LENGTH_LONG).show()
            } else {
                val file = File(castDir, "moxsh-${System.currentTimeMillis()}.cast")
                if (ExecutionEngine.startCast(id, file.absolutePath)) {
                    currentCastPath = file.absolutePath
                    recording = true
                    Toast.makeText(context, "开始录制：${file.name}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "录制启动失败", Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun replayCast(file: File) {
            val id = activeId
            showReplay = false
            if (id <= 0L) return
            replayScope.launch {
                runCatching {
                    val events = CastReplay.parse(file.readText())
                    CastReplay.play(id, events) { frameTick++ }
                }
            }
        }

        // 首启自动开一个 shell；本地包导入
        val bootState by BootstrapState.state.collectAsState()
        val retryScope = rememberCoroutineScope()
        val importLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            retryScope.launch {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { ins ->
                        val tmp = File(context.cacheDir, "bootstrap.import.zip")
                        File(tmp.parentFile, tmp.name).parentFile?.mkdirs()
                        java.io.FileOutputStream(tmp).use { ins.copyTo(it) }
                        BootstrapState.importFromLocal(context, tmp.absolutePath)
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            BootstrapState.state.collect { s ->
                if (s is BootstrapState.State.Ready && sessions.isEmpty()) {
                    runCatching { newSession() }
                }
            }
        }

        val activeSession = sessions.firstOrNull { it.id == activeId }

        Box(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .onKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown) {
                        when (ev.key) {
                            Key.V -> showControl = true
                            Key.U -> { showAi = true; aiBadge = false }
                            // P1 全局命令面板快捷键：Ctrl+K（无 Ctrl 时不拦截普通 k 输入）
                            Key.K -> { if (ev.isCtrlPressed) showPalette = true }
                            Key.One -> page = MoxshPage.TERMINAL
                            Key.Two -> page = MoxshPage.CATALOG
                            Key.Three -> page = MoxshPage.SETTINGS
                            Key.Escape -> {
                                showControl = false; showAi = false; showDrawer = false
                                showPalette = false; showSsh = false
                            }
                        }
                    }
                    false
                },
        ) {
            GlassBackdrop(performantBlur = !perfMode, modifier = Modifier.fillMaxSize())

            // ---- 三个主页面 ----
            when (page) {
                MoxshPage.TERMINAL -> TerminalPage(
                    sessions = sessions,
                    activeSession = activeSession,
                    frameTick = frameTick,
                    fontSizeSp = fontSizeSp,
                    onFontSizeChange = { fontSizeSp = it },
                    ctrlActive = ctrlActive,
                    altActive = altActive,
                    onModifiersConsumed = { uc, ua ->
                        if (uc) ctrlActive = false
                        if (ua) altActive = false
                    },
                    onToggleCtrl = { ctrlActive = !ctrlActive },
                    onToggleAlt = { altActive = !altActive },
                    onOpenDrawer = { showDrawer = true },
                    onOpenAi = { showAi = true; aiBadge = false },
                    onOpenControl = { showControl = true },
                    onOpenAccount = { context.startActivity(Intent(context, LoginActivity::class.java)) },
                    onOpenPlugins = { showPluginsTemp = true },
                    onOpenSsh = { showSsh = true },
                    onNewSession = { newSession() },
                    splitPanes = splitPanes,
                    splitVertical = splitVertical,
                    secondarySession = sessions.firstOrNull { it.id == secondaryId },
                    onSwitchSession = { switchSession(it) },
                    onToggleSplit = { toggleSplit() },
                    onToggleSplitOrientation = { splitVertical = !splitVertical },
                    extraKeys = extraKeys,
                    onEditKeys = { showKeyEditor = true },
                    recording = recording,
                    onToggleRecord = { toggleRecord() },
                    onReplay = { showReplay = true },
                    bootState = bootState,
                    onRetry = {
                        retryScope.launch { BootstrapState.begin(context) }
                    },
                    onImport = { importLauncher.launch(arrayOf("application/zip")) },
                )
                MoxshPage.CATALOG -> when (catalogTop) {
                    "distro" -> DistroManagerScreen(
                        onBack = { catalogTop = "hub" },
                        onOpenTerminal = { cmd ->
                            newSession("distro", SessionEnv.CONTAINER, "/root", cmd)
                            catalogTop = "hub"
                            page = MoxshPage.TERMINAL
                        },
                        onOpenPackageManager = { catalogTop = "pkgs" },
                    )
                    "pkgs" -> PackageManagerScreen(onBack = { catalogTop = "hub" })
                    "monitor" -> ResourceMonitorScreen(onBack = { catalogTop = "hub" })
                    "market" -> StoreScreen(onBack = { catalogTop = "hub" })
                    else -> CategoryHub(
                        onOpenDistro = { catalogTop = "distro" },
                        onOpenPkgs = { catalogTop = "pkgs" },
                        onOpenMonitor = { catalogTop = "monitor" },
                        onOpenWizard = { showWizard = true },
                        onOpenMarket = { catalogTop = "market" },
                    )
                }
                MoxshPage.SETTINGS -> SettingsScreen(
                    perfMode = perfMode,
                    onPerfModeChange = { perfMode = it },
                    fontSizeSp = fontSizeSp,
                    onFontSizeChange = { fontSizeSp = it },
                    accent = accent,
                    onAccentChange = { accent = it },
                    mirror = mirror,
                    onMirrorChange = { mirror = it },
                    onBack = { page = MoxshPage.TERMINAL },
                    onOpenVault = { showVault = true },
                    onOpenSsh = { showSsh = true },
                    onOpenPalette = { showPalette = true },
                    onPaneStateChange = { paneState = it },
                )
            }

            // ---- 插件面板（独立覆盖层，未归入三页） ----
            if (showPluginsTemp) {
                // 直接复用既有插件面板入口（与旧实现一致）
                PluginPanelHolder(onClose = { showPluginsTemp = false })
            }

            // ---- 覆盖层：会话抽屉 / 控制中心 / AI 面板 / 新手引导 ----
            if (showDrawer) {
                val visibleSessions = if (groupFilter == null) sessions
                else sessions.filter { sessionRegistry.get(it.id)?.group == groupFilter }
                SessionDrawer(
                    sessions = visibleSessions,
                    activeId = activeId,
                    onSwitch = { switchSession(it) },
                    onKill = { closeSession(it) },
                    onRename = { id, name -> renameSession(id, name) },
                    onNew = { newSession() },
                    onDismiss = { showDrawer = false },
                    groups = remember(registryTick) { sessionRegistry.groups() },
                    currentGroup = groupFilter,
                    sessionGroups = remember(sessions, registryTick) {
                        sessions.associate { it.id to (sessionRegistry.get(it.id)?.group.orEmpty()) }
                    },
                    onGroupFilter = { groupFilter = it },
                    onMoveGroup = { id, group -> moveSessionGroup(id, group) },
                    onReconnect = { reconnectSession(it) },
                )
            }
            if (showControl) {
                ControlCenter(onToggleTheme = { darkTheme = !darkTheme }, onDismiss = { showControl = false })
            }
            if (showAi) {
                AiPanel(onDismiss = { showAi = false })
            }
            if (showWizard) {
                OnboardingWizard(onFinish = { showWizard = false })
            }
            if (showReplay) {
                CastReplayDialog(
                    files = castDir.listFiles()
                        ?.filter { it.isFile && it.extension == "cast" }
                        ?.sortedByDescending { it.lastModified() }
                        ?: emptyList(),
                    onReplay = { replayCast(it) },
                    onDismiss = { showReplay = false },
                )
            }
            if (showKeyEditor) {
                ExtraKeysEditorDialog(
                    keys = extraKeys,
                    onSave = { saved ->
                        ExtraKeysPrefs.save(context, saved)
                        extraKeys = saved
                        showKeyEditor = false
                    },
                    onDismiss = { showKeyEditor = false },
                )
            }

            // ---- P1 命令面板（Ctrl+K）/ SSH 主机 / P0 凭据保险箱 ----
            if (showPalette) {
                PaletteOverlay(
                    sessions = sessions,
                    onDismiss = { showPalette = false },
                    onPassthrough = { cmd -> sendToSession(activeId, cmd + "\r") },
                    onClear = { sendToSession(activeId, "\u001b[H\u001b[2J") },
                    onCompact = { sendToSession(activeId, "\u001b[H\u001b[2J\u001b[3J") },
                    onLaunch = { entry ->
                        if (entry.id.startsWith("session:")) {
                            switchSession(entry.id.removePrefix("session:").toLongOrNull() ?: activeId)
                        } else {
                            sendToSession(activeId, entry.label.removePrefix("!") + "\r")
                        }
                    },
                )
            }
            if (showSsh) {
                SshHostsScreen(
                    onBack = { showSsh = false },
                    onConnect = { host, command -> connectSsh(host, command) },
                    onDisconnect = { hostId -> disconnectSsh(hostId) },
                    connectedHosts = sshConnected.keys.toSet(),
                )
            }
            if (showVault) {
                VaultScreen(onBack = { showVault = false })
            }

            // ---- 底部三页导航 ----
            MoxshBottomNav(
                current = page,
                onSelect = { page = it },
                showAiBadge = aiBadge,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

/**
 * 终端页（三页之一）：顶栏（☰ 抽屉 / 标题 / 账号 / 插件 / AI / 控制中心）+ 真实终端 + ExtraKeys + ＋。
 * 无活动会话时显示 bootstrap 安装进度卡（失败可重试 / 本地包导入）。
 */
@Composable
private fun TerminalPage(
    sessions: List<MoxSession>,
    activeSession: MoxSession?,
    frameTick: Long,
    fontSizeSp: Float,
    onFontSizeChange: (Float) -> Unit,
    ctrlActive: Boolean,
    altActive: Boolean,
    onModifiersConsumed: (Boolean, Boolean) -> Unit,
    onToggleCtrl: () -> Unit = {},
    onToggleAlt: () -> Unit = {},
    onOpenDrawer: () -> Unit,
    onOpenAi: () -> Unit,
    onOpenControl: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenPlugins: () -> Unit,
    onOpenSsh: () -> Unit,
    onNewSession: () -> Unit,
    splitPanes: Boolean,
    splitVertical: Boolean,
    secondarySession: MoxSession?,
    onSwitchSession: (Long) -> Unit,
    onToggleSplit: () -> Unit,
    onToggleSplitOrientation: () -> Unit,
    extraKeys: List<ExtraKey>,
    onEditKeys: () -> Unit,
    recording: Boolean,
    onToggleRecord: () -> Unit,
    onReplay: () -> Unit,
    bootState: BootstrapState.State,
    onRetry: () -> Unit,
    onImport: () -> Unit,
) {
    var retrying by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(bottom = 84.dp),
        ) {
        // ---- 顶栏 ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassIconButton("☰") { onOpenDrawer() }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (activeSession != null) "mox · ${activeSession.name}" else "moxsh",
                    color = GlassTokens.onGlass,
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                )
                if (sessions.isNotEmpty()) {
                    Text("${sessions.size} 个会话", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                }
            }
            GlassIconButton("👤") { onOpenAccount() }
            Spacer(Modifier.width(6.dp))
            GlassIconButton("✦") { onOpenPlugins() }
            Spacer(Modifier.width(6.dp))
            GlassIconButton("SSH") { onOpenSsh() }
            Spacer(Modifier.width(6.dp))
            GlassIconButton("💬") { onOpenAi() }
            Spacer(Modifier.width(6.dp))
            GlassIconButton("☀") { onOpenControl() }
        }

        // ---- 会话标签页（wezterm 式）：切换 / 新建 / 分屏 / 横纵切换 ----
        if (activeSession != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                sessions.forEach { s ->
                    val selected = s.id == activeSession.id || (splitPanes && s.id == secondarySession?.id)
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.07f))
                            .clickable { onSwitchSession(s.id) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(s.name, color = GlassTokens.onGlass, fontSize = 12.sp, maxLines = 1)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                GlassIconButton("＋") { onNewSession() }
                Spacer(Modifier.width(4.dp))
                GlassIconButton(if (splitPanes) "⊟" else "⊞") { onToggleSplit() }
                if (splitPanes) {
                    Spacer(Modifier.width(4.dp))
                    GlassIconButton(if (splitVertical) "↔" else "↕") { onToggleSplitOrientation() }
                }
                Spacer(Modifier.width(4.dp))
                GlassIconButton(if (recording) "⏹" else "⏺") { onToggleRecord() }
                Spacer(Modifier.width(4.dp))
                GlassIconButton("⏵") { onReplay() }
                Spacer(Modifier.width(4.dp))
                GlassIconButton("⌨") { onEditKeys() }
            }
        }

        // ---- 终端区：单窗 / 双窗分屏（每个 pane 一个独立 PTY 会话）----
        if (activeSession != null) {
            // 单个 pane 的复用函数：小标题条可点选为活动窗，正文仍是完整 TerminalScreen。
            @Composable
            fun pane(session: MoxSession, modifier: Modifier) {
                Column(modifier) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onSwitchSession(session.id) }
                            .padding(horizontal = 12.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (session.id == activeSession.id) "● ${session.name}" else "○ ${session.name}",
                            color = if (session.id == activeSession.id) GlassTokens.onGlass else GlassTokens.onGlassDim,
                            fontSize = 11.sp,
                        )
                    }
                    composableKey(session.id) {
                        TerminalScreen(
                            sessionId = session.id,
                            tick = frameTick,
                            fontSizeSp = fontSizeSp,
                            onFontSizeChange = onFontSizeChange,
                            ctrlActive = ctrlActive,
                            altActive = altActive,
                            onModifiersConsumed = onModifiersConsumed,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                        )
                    }
                }
            }

            if (splitPanes && secondarySession != null && secondarySession.id != activeSession.id) {
                if (splitVertical) {
                    Column {
                        pane(activeSession, Modifier.weight(1f))
                        pane(secondarySession, Modifier.weight(1f))
                    }
                } else {
                    Row {
                        pane(activeSession, Modifier.weight(1f))
                        pane(secondarySession, Modifier.weight(1f))
                    }
                }
            } else {
                composableKey(activeSession.id) {
                    TerminalScreen(
                        sessionId = activeSession.id,
                        tick = frameTick,
                        fontSizeSp = fontSizeSp,
                        onFontSizeChange = onFontSizeChange,
                        ctrlActive = ctrlActive,
                        altActive = altActive,
                        onModifiersConsumed = onModifiersConsumed,
                        modifier = Modifier
                            .weight(1f)
                            .padding(10.dp),
                    )
                }
            }
        } else {
            GlassSurface(
                Modifier
                    .weight(1f)
                    .padding(10.dp)
                    .fillMaxWidth(),
                tint = GlassTokens.termTint,
            ) {
                when (val s = bootState) {
                    is BootstrapState.State.Running -> Column(
                        Modifier.fillMaxWidth().wrapContentSize(Alignment.Center).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("正在准备运行环境", color = GlassTokens.onGlass)
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = { s.progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(10.dp))
                        Text(s.message, color = GlassTokens.onGlassDim)
                    }
                    is BootstrapState.State.Failed -> Column(
                        Modifier.fillMaxWidth().wrapContentSize(Alignment.Center).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("运行环境安装失败", color = GlassTokens.onGlass)
                        Spacer(Modifier.height(8.dp))
                        Text(s.message, color = GlassTokens.onGlassDim)
                        Spacer(Modifier.height(14.dp))
                        Button(enabled = !retrying, onClick = { retrying = true; onRetry(); retrying = false }) {
                            Text(if (retrying) "重试中…" else "重试")
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = onImport) { Text("从本地包导入") }
                    }
                    else -> Text("没有活动会话，点击右下角 + 新建", color = GlassTokens.onGlassDim, modifier = Modifier.padding(16.dp))
                }
            }
        }

        // ---- ExtraKeys ----
        GlassBottomBar(
            ctrlActive = ctrlActive,
            altActive = altActive,
            onToggleCtrl = onToggleCtrl,
            onToggleAlt = onToggleAlt,
            onKey = { seq -> activeSession?.let { sendToSession(it.id, seq) } },
            keys = extraKeys,
        )
        }
        // ---- 新建会话（Box 直接子节点，align 在 BoxScope 内生效）----
        GlassFAB(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 96.dp),
        ) { onNewSession() }
    }
}

/**
 * 插件面板占位：复用既有 PluginPanelScreen（与旧实现一致）。
 * 独立抽取便于终端页以回调方式打开，不污染三页导航。
 */
@Composable
private fun PluginPanelHolder(onClose: () -> Unit) {
    PluginPanelScreen(onBack = onClose)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MoxshRoot()
        }
    }
}
