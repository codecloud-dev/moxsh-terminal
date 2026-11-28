package com.moxsh.plugin

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.moxsh.shared.ExecutionEngine

/**
 * AIDL 插件服务端：外部应用经 [IMoxshPluginApi] 发送输入 / 读状态。
 * 权限由 Manifest 的 com.moxsh.permission.PLUGIN_IPC 守卫；
 * 本服务不暴露文件、凭证或任意命令执行，仅投递到已存在的 PTY 会话。
 */
class MoxshPluginApiService : Service() {

    private val binder = object : IMoxshPluginApi.Stub() {
        override fun sendInput(sessionId: Long, data: String?): Int {
            if (data.isNullOrEmpty() || data.length > MAX_INPUT_CHARS) return ERR_ARGUMENT
            val payload = data.toByteArray(Charsets.UTF_8)
            if (payload.size > MAX_INPUT_BYTES) return ERR_ARGUMENT
            return if (ExecutionEngine.write(sessionId, payload)) 0 else ERR_NO_SESSION
        }

        override fun cwd(sessionId: Long): String = ExecutionEngine.cwd(sessionId)

        override fun listSessions(): LongArray = ExecutionEngine.sessionIds()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private companion object {
        const val MAX_INPUT_CHARS = 4096
        const val MAX_INPUT_BYTES = 8192
        const val ERR_ARGUMENT = -1
        const val ERR_NO_SESSION = -2
    }
}
