package com.moxsh.ui.settings

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions

import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.shared.core.AesGcmAead
import com.moxsh.shared.core.CredentialRecord
import com.moxsh.shared.core.UnlockResult
import com.moxsh.shared.core.VaultOutcome
import com.moxsh.shared.core.VaultStore
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import java.io.File

/**
 * 凭据保险箱设置页（P0）：打开 / 新增 / 列出 / 删除 / 导出 / 导入。
 *
 * 双因素 = 设备属性 + 本地口令。设备属性取 Build 中**不随 OTA 变化**的 Manufacturing/
 * Model/Device/Brand/Product；不接 BiometricPrompt / 指纹硬件（无权限与硬件依赖），
 * 换设备会返回 WRONG_DEVICE，须用导出封包在新设备重新封存。
 */
@Composable
fun VaultScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember {
        VaultStore(
            file = File(context.filesDir, "credvault/vault.bin"),
            aead = AesGcmAead(),
            attrs = deviceAttrs(),
            iterations = 100_000,
        )
    }
    var unlocked by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var records by remember { mutableStateOf<List<CredentialRecord>>(emptyList()) }
    var message by remember { mutableStateOf(if (store.hasVault()) "已锁定，输入本地口令解锁" else "尚未创建保险箱，设置口令后创建") }
    var showAdd by remember { mutableStateOf(false) }
    var newLabel by remember { mutableStateOf("") }
    var newUser by remember { mutableStateOf("") }
    var newSecret by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<CredentialRecord?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        context.contentResolver.openInputStream(uri)?.use { input ->
            val ok = store.importEnvelope(input.readBytes().toString(Charsets.UTF_8))
            message = if (ok) "封包已导入，请重新解锁（仅同设备可用）" else "封包无效"
            if (ok) { unlocked = false; records = emptyList() }
        }
    }

    fun refresh() {
        when (val r = store.list(passphrase)) {
            is VaultOutcome.Ok -> { records = r.value; unlocked = true; message = "已解锁：${r.value.size} 条凭据" }
            is VaultOutcome.Denied -> { unlocked = false; message = unlockMessage(r.result) }
            VaultOutcome.WriteFailed -> message = "读取失败"
        }
    }

    fun doCreate() {
        if (passphrase.length < 6) { message = "口令至少 6 位"; return }
        val r = store.create(passphrase)
        message = if (r is VaultOutcome.Ok) "保险箱已创建，已解锁" else "创建失败"
        if (r is VaultOutcome.Ok) refresh()
    }

    fun mutate(action: () -> VaultOutcome<Unit>, success: String) {
        when (action()) {
            is VaultOutcome.Ok -> { message = success; refresh() }
            is VaultOutcome.Denied -> message = "会话已锁定，请重新打开保险箱"
            VaultOutcome.WriteFailed -> message = "写入失败（磁盘或封包异常）"
        }
    }

    DisposableEffect(Unit) { onDispose { store.lock() } }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        GlassSurface(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("←", color = GlassTokens.onGlass, fontSize = 18.sp,
                    modifier = Modifier.clickable { onBack() }
                        .semantics { contentDescription = "返回设置" }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
                Spacer(Modifier.width(10.dp))
                Text("凭据保险箱", color = GlassTokens.onGlass, fontSize = 18.sp)
            }
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // ① 解锁 / 创建
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("本地口令 + 设备属性（双因素）", color = GlassTokens.onGlass)
                Text(
                    "设备属性取 Build 稳定字段（MANUFACTURER / MODEL / DEVICE / BRAND / PRODUCT）；" +
                        "未接指纹硬件，换设备需重新封存。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                VaultField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    hint = "本地口令（至少 6 位）",
                    password = true,
                    label = "保险箱口令",
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VaultButton(if (store.hasVault()) "打开保险箱" else "创建保险箱") {
                        if (store.hasVault()) refresh() else doCreate()
                    }
                    if (unlocked) VaultButton("立即锁定") {
                        store.lock(); unlocked = false; records = emptyList(); message = "已锁定"
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(message, color = GlassTokens.onGlassDim, fontSize = 12.sp)
            }

            // ② 凭据列表 + 新增 / 删除
            GlassSurface(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("凭据（${records.size}）", color = GlassTokens.onGlass, modifier = Modifier.weight(1f))
                    VaultButton("新增凭据", enabled = unlocked) { showAdd = !showAdd }
                }
                Spacer(Modifier.height(8.dp))
                if (!unlocked) {
                    Text("解锁后可新增、列出与删除凭据", color = GlassTokens.onGlassDim, fontSize = 12.sp)
                } else if (records.isEmpty()) {
                    Text("暂无凭据，点「新增凭据」添加", color = GlassTokens.onGlassDim, fontSize = 12.sp)
                } else {
                    records.forEach { r ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(r.label, color = GlassTokens.onGlass, fontSize = 13.sp)
                                Text(
                                    "${r.username.ifBlank { "—" }} · ${r.secret.take(2)}…",
                                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                                )
                            }
                            Text("删除", color = Color(0xFFFF8A80), fontSize = 12.sp,
                                modifier = Modifier.clickable { pendingDelete = r }
                                    .semantics { contentDescription = "删除凭据 ${r.label}" }
                                    .padding(8.dp))
                        }
                    }
                }
                if (showAdd && unlocked) {
                    Spacer(Modifier.height(8.dp))
                    VaultField(newLabel, { newLabel = it }, "名称（如 GitHub）", label = "凭据名称")
                    Spacer(Modifier.height(6.dp))
                    VaultField(newUser, { newUser = it }, "用户名（可选）", label = "凭据用户名")
                    Spacer(Modifier.height(6.dp))
                    VaultField(newSecret, { newSecret = it }, "口令 / Token", password = true, label = "凭据内容")
                    Spacer(Modifier.height(8.dp))
                    VaultButton("保存凭据", enabled = newLabel.isNotBlank()) {
                        mutate(
                            { store.add(passphrase, CredentialRecord(newLabel.trim(), newLabel.trim(), newUser.trim(), newSecret)) },
                            "凭据已保存",
                        )
                        newLabel = ""; newUser = ""; newSecret = ""; showAdd = false
                    }
                }
            }

            // ③ 导入 / 导出
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("封包导入 / 导出", color = GlassTokens.onGlass)
                Text(
                    "导出为 base64 封包（含设备绑定信息，仅同设备或重新封存后可导入）。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VaultButton("导出封包") {
                        val env = store.exportEnvelope()
                        if (env == null) {
                            message = "尚无封包可导出"
                        } else {
                            val out = File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS), "moxsh-vault.txt")
                            out.parentFile?.mkdirs()
                            out.writeText(env)
                            message = "已导出：${out.absolutePath}"
                            Toast.makeText(context, "封包已导出到文档目录", Toast.LENGTH_SHORT).show()
                        }
                    }
                    VaultButton("导入封包") { importLauncher.launch(arrayOf("text/plain", "*/*")) }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除凭据「${target.label}」？") },
            text = { Text("删除后立即重新封存，无法撤销。") },
            confirmButton = {
                VaultButton("删除") {
                    mutate({ store.remove(passphrase, target.id) }, "已删除 ${target.label}")
                    pendingDelete = null
                }
            },
            dismissButton = { VaultButton("取消") { pendingDelete = null } },
        )
    }
}

private fun deviceAttrs(): Map<String, String> = mapOf(
    "manufacturer" to Build.MANUFACTURER,
    "model" to Build.MODEL,
    "device" to Build.DEVICE,
    "brand" to Build.BRAND,
    "product" to Build.PRODUCT,
)

private fun unlockMessage(result: UnlockResult): String = when (result) {
    UnlockResult.SUCCESS -> "已解锁"
    UnlockResult.NO_VAULT -> "尚无保险箱"
    UnlockResult.WRONG_DEVICE -> "设备属性不匹配：换设备后须重新封存"
    UnlockResult.WRONG_PASSPHRASE -> "口令错误"
    UnlockResult.CORRUPT -> "封包损坏"
}

@Composable
private fun VaultField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    password: Boolean = false,
    label: String,
) {
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, GlassTokens.stroke, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
            .semantics { contentDescription = label },
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = GlassTokens.onGlass, fontSize = 13.sp),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else KeyboardType.Text),
            decorationBox = { inner -> if (value.isEmpty()) Text(hint, color = GlassTokens.onGlassDim, fontSize = 12.sp); inner() },
        )
    }
}

@Composable
private fun VaultButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(if (enabled) Color.White.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.05f))
            .border(1.dp, GlassTokens.stroke, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics { contentDescription = text },
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) GlassTokens.onGlass else GlassTokens.onGlassDim, fontSize = 12.sp)
    }
}
