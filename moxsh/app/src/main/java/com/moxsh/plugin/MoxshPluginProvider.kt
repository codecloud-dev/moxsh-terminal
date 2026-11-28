package com.moxsh.plugin

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import com.moxsh.shared.ExecutionEngine

/**
 * ContentProvider 形态的插件入口（对标 Termux Tasker 接口）。
 *
 * 两种用法：
 *  - `content://com.moxsh.plugin/input` + [insert]：`ContentValues["data"]`，可选 `session`（默认活动会话）。
 *  - [call]：`send_input` / `cwd` / `list_sessions`，参数放 Bundle。
 *
 * 同样由 PLUGIN_IPC 权限守卫；所有输入长度受限，失败返回明确结果而非抛异常。
 */
class MoxshPluginProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
        "send_input" -> Bundle().apply {
            val id = extras?.getLong(KEY_SESSION, ExecutionEngine.activeSessionId) ?: -1L
            val data = extras?.getString(KEY_DATA)
            if (data.isNullOrEmpty() || data.length > MAX_INPUT_CHARS) {
                putInt(KEY_RESULT, ERR_ARGUMENT)
            } else {
                val bytes = data.toByteArray(Charsets.UTF_8)
                putInt(
                    KEY_RESULT,
                    if (bytes.size <= MAX_INPUT_BYTES && ExecutionEngine.write(id, bytes)) 0 else ERR_NO_SESSION
                )
            }
        }
        "cwd" -> Bundle().apply {
            val id = extras?.getLong(KEY_SESSION, ExecutionEngine.activeSessionId) ?: -1L
            putString(KEY_RESULT, ExecutionEngine.cwd(id))
        }
        "list_sessions" -> Bundle().apply {
            putLongArray(KEY_RESULT, ExecutionEngine.sessionIds())
        }
        else -> super.call(method, arg, extras)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (uri != URI_INPUT) return null
        val data = values?.getAsString(KEY_DATA) ?: return null
        if (data.isEmpty() || data.length > MAX_INPUT_CHARS) return null
        val id = if (values.containsKey(KEY_SESSION)) values.getAsLong(KEY_SESSION)
        else ExecutionEngine.activeSessionId
        val bytes = data.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_INPUT_BYTES) return null
        return if (ExecutionEngine.write(id, bytes)) Uri.parse("$AUTHORITY/$PATH_RESULT/${id}") else null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = when (uri) {
        URI_SESSIONS -> MatrixCursor(arrayOf("id", "cwd")).apply {
            ExecutionEngine.sessionIds().forEach { id -> addRow(arrayOf(id, ExecutionEngine.cwd(id))) }
        }
        else -> null
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun getType(uri: Uri): String? = when (uri) {
        URI_SESSIONS -> "vnd.android.cursor.dir/com.moxsh.plugin.session"
        else -> null
    }

    private companion object {
        const val AUTHORITY = "com.moxsh.plugin"
        const val PATH_INPUT = "input"
        const val PATH_SESSIONS = "sessions"
        const val PATH_RESULT = "result"
        val URI_INPUT: Uri = Uri.parse("content://$AUTHORITY/$PATH_INPUT")
        val URI_SESSIONS: Uri = Uri.parse("content://$AUTHORITY/$PATH_SESSIONS")
        const val KEY_SESSION = "session"
        const val KEY_DATA = "data"
        const val KEY_RESULT = "result"
        const val MAX_INPUT_CHARS = 4096
        const val MAX_INPUT_BYTES = 8192
        const val ERR_ARGUMENT = -1
        const val ERR_NO_SESSION = -2
    }
}
