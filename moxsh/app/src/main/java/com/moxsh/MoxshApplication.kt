package com.moxsh

import android.app.Application
import android.content.Intent
import com.moxsh.auth.SessionStore
import com.moxsh.cloud.CommandHistoryStore
import com.moxsh.shared.BootstrapState
import com.moxsh.shared.ExecutionEngine
import com.moxsh.shared.ProotManager
import com.moxsh.ui.settings.MoxshPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 应用入口。
 *
 * 职责（已全部实现，M1/M3/M5 缺口收尾）：
 *  1. 启动前台保活服务（M4）：进程常驻承载 ExecutionEngine 泵循环，
 *     对抗 Android 12+ Phantom Process Killer 与后台回收（架构 §5/§7）。
 *  2. 运行环境就绪流水线（M5）：未初始化则自动执行
 *     `BootstrapInstaller.install`（国内 CDN 优先 + SHA-256 校验 + 解压）
 *     → `CompatShim.ensurePrefixLayout`（$PREFIX 目录骨架 + env/ld 配置）。
 *     进度经 [BootstrapState.state]（StateFlow）广播，小白引导向导与首页
 *     玻璃进度卡 collect 渲染，用户全程不需要知道 $PREFIX 的存在。
 *
 * 注意：运行环境 100% 自研，不依赖 Termux 任何代码。
 */
class MoxshApplication : Application() {

    /** 应用级作用域：SupervisorJob 保证子协程失败互不影响；进程存活期间有效。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // 前台保活（应用冷启动时进程处于前台，满足 FGS 启动限制；Service.onCreate 内 startForeground）
        // P1 修复：插件 Receiver（Tasker/Boot/Widget）可从后台拉起本进程，此时
        // startForegroundService 在 Android 12+ 抛 ForegroundServiceStartNotAllowedException
        // 直接崩溃。防御性捕获并降级为普通 startService（后台场景只保泵不弹通知）。
        runCatching {
            startForegroundService(Intent(this, MoxshSessionService::class.java))
        }.onFailure {
            runCatching { startService(Intent(this, MoxshSessionService::class.java)) }
        }

        // 插件宿主装配（D5 体系②）：内置原生玻璃插件注册 + 会话事件桥
        PluginManager.init(this)

        // PRoot 容器管理器初始化（发行版安装/删除/登录命令的 Kotlin 数据层，
        // 实际 shell out 到运行时下载的 moxsh-proot-distro 外部 CLI，不走 JNI）
        ProotManager.init(this)

        // 命令捕获：本地历史无条件落盘（Ctrl-R 搜索用），云队列仅「已登录 + 用户开启」时入队；
        // 捕获在输入写入 PTY 成功后透传，任何异常不影响终端输入主路径。
        ExecutionEngine.inputRecorder = { data ->
            runCatching { CommandHistoryStore.recordLocal(this, data) }
            if (MoxshPrefs.cloudSync(this) && SessionStore.isLoggedIn(this)) {
                runCatching { CommandHistoryStore.onInput(this, data) }
            }
        }

        // 运行环境就绪流水线：幂等（已就绪直接 Ready；失败进 BootstrapState.Failed，
        // UI 可引导重试或走 BootstrapInstaller.installFromLocal 离线导入）
        appScope.launch { BootstrapState.begin(this@MoxshApplication) }
    }
}
