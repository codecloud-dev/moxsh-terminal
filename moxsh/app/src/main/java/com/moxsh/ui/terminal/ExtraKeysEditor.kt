package com.moxsh.ui.terminal

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.shape.RoundedCornerShape
import com.moxsh.ui.component.DEFAULT_EXTRA_KEYS
import com.moxsh.ui.component.ExtraKey
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import com.moxsh.ui.component.decodeKeySeq
import org.json.JSONArray
import org.json.JSONObject

/** 扩展键位配置持久化：只存应用私有目录，不联网。 */
object ExtraKeysPrefs {
    private const val PREF = "moxsh_extra_keys"
    private const val KEY_DATA = "keys_v1"

    fun load(ctx: Context): List<ExtraKey> = runCatching {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_DATA, null)
            ?: return DEFAULT_EXTRA_KEYS
        val arr = JSONArray(raw)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ExtraKey(
                label = o.optString("label"),
                tap = o.optString("tap"),
                longPress = o.optString("longPress"),
                swipe = o.optString("swipe"),
                modifier = o.optBoolean("modifier"),
            )
        }.ifEmpty { DEFAULT_EXTRA_KEYS }
    }.getOrDefault(DEFAULT_EXTRA_KEYS)

    fun save(ctx: Context, keys: List<ExtraKey>) {
        val arr = JSONArray()
        keys.forEach { k ->
            arr.put(
                JSONObject()
                    .put("label", k.label)
                    .put("tap", k.tap)
                    .put("longPress", k.longPress)
                    .put("swipe", k.swipe)
                    .put("modifier", k.modifier)
            )
        }
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_DATA, arr.toString()).apply()
        }
    }

    fun reset(ctx: Context) {
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_DATA).apply()
        }
    }
}

/** 编辑态：把真实控制符显示成可读转义，保存时再还原。 */
private fun encodeKeySeq(s: String): String = s
    .replace("\u001b", "\\e")
    .replace("\t", "\\t")
    .replace("\r", "\\r")
    .replace("\n", "\\n")

private fun <T> List<T>.withReplaced(index: Int, value: T): List<T> =
    mapIndexed { i, v -> if (i == index) value else v }

/**
 * 扩展键位编辑器：每键可配「点按 / 长按宏 / 横滑宏」三段序列。
 * 序列写法：`\e`=ESC、`\t`=Tab、`\r`=回车、`\n`=换行，其余按字面发送。
 */
@Composable
fun ExtraKeysEditorDialog(
    keys: List<ExtraKey>,
    onSave: (List<ExtraKey>) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(keys) }
    Dialog(onDismissRequest = onDismiss) {
        GlassSurface(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("自定义扩展键位", color = GlassTokens.onGlass, fontSize = 16.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "序列支持 \\e \\t \\r \\n；带 · 的键有宏",
                color = GlassTokens.onGlassDim,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.heightIn(max = 420.dp).fillMaxWidth()) {
                itemsIndexed(draft) { index, key ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .padding(10.dp),
                    ) {
                        KeyField("显示名", encodeKeySeq(key.label)) { v ->
                            draft = draft.withReplaced(index, key.copy(label = v))
                        }
                        KeyField("点按", encodeKeySeq(key.tap)) { v ->
                            draft = draft.withReplaced(index, key.copy(tap = decodeKeySeq(v)))
                        }
                        KeyField("长按宏", encodeKeySeq(key.longPress)) { v ->
                            draft = draft.withReplaced(index, key.copy(longPress = decodeKeySeq(v)))
                        }
                        KeyField("横滑宏", encodeKeySeq(key.swipe)) { v ->
                            draft = draft.withReplaced(index, key.copy(swipe = decodeKeySeq(v)))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("修饰键（只切 Ctrl/Alt）", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                            Spacer(Modifier.weight(1f))
                            Switch(
                                checked = key.modifier,
                                onCheckedChange = { draft = draft.withReplaced(index, key.copy(modifier = it)) },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { draft = DEFAULT_EXTRA_KEYS }) { Text("恢复默认") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("取消") }
                Button(onClick = { onSave(draft) }) { Text("保存") }
            }
        }
    }
}

@Composable
private fun KeyField(label: String, value: String, onChange: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = GlassTokens.onGlassDim, fontSize = 11.sp, modifier = Modifier.weight(0.32f))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier
                .weight(0.68f)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White.copy(alpha = 0.08f))
                .padding(horizontal = 8.dp, vertical = 5.dp),
            textStyle = TextStyle(color = GlassTokens.onGlass, fontSize = 12.sp),
            singleLine = true,
            maxLines = 1,
        )
    }
}
