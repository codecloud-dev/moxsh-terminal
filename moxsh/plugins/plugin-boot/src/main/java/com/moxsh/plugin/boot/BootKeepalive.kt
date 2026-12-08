package com.moxsh.plugin.boot

import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 会话保活的「开关 + 真实启动入口」（P0）。
 *
 * 保活载体是宿主 app 的前台服务 `com.moxsh.MoxshSessionService`。plugin-boot
 * 不能直接依赖 app 模块（依赖方向相反），因此用显式组件名跨模块启动——这是
 * Android 的标准组件调用方式，不是空壳：服务真实存在并在 AndroidManifest 注册。
 *
 * 开关位写在宿主共用的 `moxsh_prefs`（与 app 的 MoxshPrefs 同一文件），默认开。
 * 三个真实入口都经此对象：
 *  - [MoxshApplication.onCreate]：应用冷启动按开关决定是否拉起服务；
 *  - [BootReceiver]：开机自启后按开关恢复保活；
 *  - [BootGlassActivity]：用户可点开关即时开/关（不必重启应用）。
 */
object BootKeepalive {
    const val PREFS = "moxsh_prefs"
    const val KEY_ENABLED = "session_keepalive"
    private const val SERVICE_CLASS = "com.moxsh.MoxshSessionService"

    private fun serviceIntent(ctx: Context): Intent =
        Intent().setClassName(ctx.packageName, SERVICE_CLASS)

    /** 当前是否开启保活（缺省开：保持既有行为，不因升级悄悄关掉）。 */
    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    /** 持久化开关，并立即把开/关作用到真实服务。 */
    fun setEnabled(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, value).apply()
        if (value) start(ctx) else stop(ctx)
    }

    /** 拉起前台服务；后台场景（开机广播等）FGS 被拒时降级为普通 startService。 */
    fun start(ctx: Context): Boolean {
        val intent = serviceIntent(ctx)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }
        return if (started.isSuccess) true
        else runCatching { ctx.startService(intent) }.isSuccess
    }

    /** 立即停止保活服务（用户显式关闭时生效，不等进程重启）。 */
    fun stop(ctx: Context) {
        runCatching { ctx.stopService(serviceIntent(ctx)) }
    }

    /** 冷启动 / 开机恢复的统一入口。 */
    fun apply(ctx: Context) {
        if (enabled(ctx)) start(ctx) else stop(ctx)
    }
}
