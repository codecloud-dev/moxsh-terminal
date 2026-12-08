package com.moxsh.ui.ssh

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.shared.core.ForwardKind
import com.moxsh.shared.core.ForwardRule
import com.moxsh.shared.core.SshCommand
import com.moxsh.shared.core.SshCrypto
import com.moxsh.shared.core.SshHost
import com.moxsh.shared.core.SshKeyMeta
import com.moxsh.shared.core.SshStore
import com.moxsh.shared.core.TrustDecision
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import com.moxsh.ui.widgets.GlassButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * SSH 主机管理（P0 四能力的真实 App 入口）。
 *
 * 主机增删改 / 端口转发 / 首次指纹信任 / Ed25519 密钥管理全部落 Kotlin 配置层
 * （与 Rust ssh.rs 同类 TSV 格式），连接通过真实 PTY 执行 OpenSSH 客户端：
 * TODO_JNI：Rust ssh.rs 的原生传输尚未暴露 JNI，本页不编造 native 方法；
 * 传输由 OpenSSH 二进制承担，信任判定由 [SshStore] + StrictHostKeyChecking=yes 强制生效。
 */
@Composable
fun SshHostsScreen(
    onBack: () -> Unit,
    onConnect: (SshHost, String) -> Unit,
    onDisconnect: (String) -> Unit,
    connectedHosts: Set<String> = emptySet(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SshStore(File(context.filesDir, "ssh")) }
    var hosts by remember { mutableStateOf(store.hosts()) }
    var selectedId by remember { mutableStateOf(hosts.firstOrNull()?.id.orEmpty()) }
    var message by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }

    var editId by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var hostname by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var username by remember { mutableStateOf("root") }
    var keyId by remember { mutableStateOf("") }

    var fKind by remember { mutableStateOf(ForwardKind.LOCAL) }
    var fListen by remember { mutableStateOf("127.0.0.1") }
    var fListenPort by remember { mutableStateOf("8080") }
    var fTarget by remember { mutableStateOf("127.0.0.1") }
    var fTargetPort by remember { mutableStateOf("80") }

    var keys by remember { mutableStateOf(store.keys()) }
    var newKeyName by remember { mutableStateOf("") }
    var newKeyPass by remember { mutableStateOf("") }

    // 指纹确认对话框：keyscan 取到真实主机公钥后按协议判定 New/Trusted/Changed
    var pendingTrust by remember { mutableStateOf<TrustPrompt?>(null) }

    fun refresh() {
        hosts = store.hosts()
        keys = store.keys()
        if (hosts.none { it.id == selectedId }) selectedId = hosts.firstOrNull()?.id.orEmpty()
    }

    fun resetForm() {
        editId = ""; alias = ""; hostname = ""; port = "22"; username = "root"; keyId = ""
        showAdd = false
    }

    fun startEdit(host: SshHost) {
        editId = host.id
        alias = host.alias; hostname = host.hostname; port = host.port.toString()
        username = host.username; keyId = host.keyId
        showAdd = true
    }

    fun saveHost() {
        val host = SshHost(
            id = editId.ifBlank { alias.ifBlank { hostname }.trim().replace(Regex("[^A-Za-z0-9._-]"), "-") },
            alias = alias.trim(), hostname = hostname.trim(),
            port = port.toIntOrNull() ?: 22, username = username.trim(), keyId = keyId.trim(),
        )
        if (!host.valid()) {
            message = "主机字段非法：id/主机名/用户名仅允许字母数字与 . _ @ : -，端口 1..65535"
            return
        }
        val ok = if (editId.isBlank()) store.addHost(host) else store.updateHost(host)
        message = if (ok) "主机已保存" else "保存失败（id 重复或配置非法）"
        if (ok) { selectedId = host.id; refresh(); resetForm() }
    }

    fun connect(host: SshHost) {
        scope.launch {
            val forwards = store.forwards(host.id)
            // 先用 ssh-keyscan 取真实主机公钥，计算指纹并做三态判定
            val scanned = withContext(Dispatchers.IO) { keyScan(host) }
            if (scanned == null) {
                // keyscan 不可用（设备未装 OpenSSH 工具）：明确告知，改为 ssh 客户端自行询问，
                // 不伪装指纹、不静默信任。
                val cmd = SshCommand.build(host, store.opensshKnownFile, store.keyDir, forwards, strict = false)
                onConnect(host, cmd)
                message = "未找到 ssh-keyscan：由终端内 ssh 自行显示指纹并询问，请核对后再输入 yes"
                return@launch
            }
            val decision = store.decision(host.hostname, scanned.keyType, scanned.blob)
            if (decision is TrustDecision.New || decision is TrustDecision.Changed) {
                pendingTrust = TrustPrompt(host, scanned.keyType, scanned.blob,
                    SshCrypto.fingerprint(scanned.blob).orEmpty(), decision)
            } else {
                onConnect(host, SshCommand.build(host, store.opensshKnownFile, store.keyDir, forwards, strict = true))
                message = "已信任指纹，连接中"
            }
        }
    }

    fun addForward() {
        val id = "$selectedId:${System.currentTimeMillis().toString().takeLast(5)}"
        val rule = ForwardRule(
            id = id, kind = fKind, listenHost = fListen.trim(),
            listenPort = fListenPort.toIntOrNull() ?: 0,
            targetHost = if (fKind == ForwardKind.DYNAMIC) "" else fTarget.trim(),
            targetPort = if (fKind == ForwardKind.DYNAMIC) 0 else fTargetPort.toIntOrNull() ?: 0,
        )
        message = if (store.addForward(rule)) "转发规则已添加" else "转发规则非法（端口 1..65535）"
    }

    fun createKey() {
        scope.launch {
            val id = newKeyName.trim().ifBlank { "ed${System.currentTimeMillis().toString().takeLast(6)}" }
            val dir = store.keyDir.apply { mkdirs() }
            val private = File(dir, "key-$id")
            val pub = File(dir, "key-$id.pub")
            val ok = withContext(Dispatchers.IO) {
                try {
                    val p = ProcessBuilder(
                        "ssh-keygen", "-t", "ed25519", "-f", private.absolutePath,
                        "-N", newKeyPass, "-C", "moxsh-$id",
                    ).redirectErrorStream(true).start()
                    p.inputStream.use { it.readBytes() }
                    p.waitFor(20, TimeUnit.SECONDS) && pub.exists()
                } catch (_: Exception) {
                    false
                }
            }
            if (ok && pub.exists()) {
                val blob = pub.readText().trim().split(Regex("\\s+")).getOrNull(1).orEmpty()
                val hex = runCatching { Base64.getDecoder().decode(blob).joinToString("") { "%02x".format(it.toInt() and 0xff) } }
                    .getOrDefault("")
                if (store.addKey(SshKeyMeta(id, hex, "moxsh-$id"))) {
                    keys = store.keys(); message = "Ed25519 密钥 $id 已生成（私钥口令加密存私有目录）"
                } else message = "密钥元数据写入失败"
            } else {
                message = "未找到 ssh-keygen 或生成失败（需要设备提供 OpenSSH 工具）"
            }
            newKeyName = ""; newKeyPass = ""
        }
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        GlassSurface(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("←", color = GlassTokens.onGlass, fontSize = 18.sp,
                    modifier = Modifier.clickable { onBack() }
                        .semantics { contentDescription = "返回设置" }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
                Spacer(Modifier.width(8.dp))
                Text("SSH 主机", color = GlassTokens.onGlass, fontSize = 18.sp)
            }
        }
        Text(message, color = GlassTokens.onGlassDim, fontSize = 11.sp, modifier = Modifier.padding(bottom = 8.dp))

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // ① 主机列表
            GlassSurface(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("主机（${hosts.size}）", color = GlassTokens.onGlass, modifier = Modifier.weight(1f))
                    GlassButton("＋ 新建") { resetForm(); showAdd = true }
                }
                Spacer(Modifier.height(8.dp))
                if (hosts.isEmpty()) {
                    Text("暂无主机，点「＋ 新建」添加", color = GlassTokens.onGlassDim, fontSize = 12.sp)
                }
                hosts.forEach { h ->
                    val selected = h.id == selectedId
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.04f))
                            .clickable { selectedId = h.id }
                            .padding(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(h.alias.ifBlank { h.id }, color = GlassTokens.onGlass, fontSize = 14.sp,
                                modifier = Modifier.weight(1f))
                            Text(
                                if (h.id in connectedHosts) "已连接" else "未连接",
                                color = if (h.id in connectedHosts) Color(0xFF30D158) else GlassTokens.onGlassDim,
                                fontSize = 11.sp,
                            )
                        }
                        Text("${h.username}@${h.hostname}:${h.port}${if (h.keyId.isBlank()) "" else " · 密钥 ${h.keyId}"}",
                            color = GlassTokens.onGlassDim, fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassButton("连接") { connect(h) }
                            if (h.id in connectedHosts) {
                                GlassButton("断开") { onDisconnect(h.id); message = "已断开 ${h.alias}" }
                            }
                            GlassButton("编辑") { startEdit(h) }
                            GlassButton("删除") {
                                store.removeHost(h.id); refresh(); message = "已删除 ${h.alias}"
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                if (showAdd) {
                    Spacer(Modifier.height(10.dp))
                    Text(if (editId.isBlank()) "新建主机" else "编辑主机", color = GlassTokens.onGlass, fontSize = 13.sp)
                    SshField(alias, { alias = it }, "别名", "主机别名")
                    Spacer(Modifier.height(4.dp))
                    SshField(hostname, { hostname = it }, "主机名 / IP", "主机名")
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) { SshField(port, { port = it }, "端口", "端口") }
                        Box(Modifier.weight(2f)) { SshField(username, { username = it }, "用户名", "用户名") }
                    }
                    Spacer(Modifier.height(4.dp))
                    SshField(keyId, { keyId = it }, "密钥 id（留空用默认/代理）", "密钥 id")
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassButton("保存", filled = true) { saveHost() }
                        GlassButton("取消") { resetForm() }
                    }
                }
            }

            // ② 端口转发（选中主机）
            if (selectedId.isNotBlank()) {
                GlassSurface(Modifier.fillMaxWidth()) {
                    Text("端口转发 · ${hosts.firstOrNull { it.id == selectedId }?.alias ?: selectedId}",
                        color = GlassTokens.onGlass, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(ForwardKind.LOCAL, ForwardKind.REMOTE, ForwardKind.DYNAMIC).forEach { k ->
                            GlassButton(k.wire, filled = fKind == k) { fKind = k }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.weight(2f)) { SshField(fListen, { fListen = it }, "监听地址", "监听地址") }
                        Box(Modifier.weight(1f)) { SshField(fListenPort, { fListenPort = it }, "监听端口", "监听端口") }
                    }
                    if (fKind != ForwardKind.DYNAMIC) {
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.weight(2f)) { SshField(fTarget, { fTarget = it }, "目标地址", "目标地址") }
                            Box(Modifier.weight(1f)) { SshField(fTargetPort, { fTargetPort = it }, "目标端口", "目标端口") }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    GlassButton("添加转发规则") { addForward() }
                    Spacer(Modifier.height(8.dp))
                    val forwards = store.forwards(selectedId)
                    if (forwards.isEmpty()) Text("暂无转发规则", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                    forwards.forEach { r ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                when (r.kind) {
                                    ForwardKind.LOCAL -> "-L ${r.listenHost}:${r.listenPort} → ${r.targetHost}:${r.targetPort}"
                                    ForwardKind.REMOTE -> "-R ${r.listenHost}:${r.listenPort} → ${r.targetHost}:${r.targetPort}"
                                    ForwardKind.DYNAMIC -> "-D ${r.listenHost}:${r.listenPort}"
                                },
                                color = GlassTokens.onGlassDim, fontSize = 11.sp, modifier = Modifier.weight(1f),
                            )
                            Text("删除", color = Color(0xFFFF8A80), fontSize = 11.sp,
                                modifier = Modifier.clickable { store.removeForward(r.id) }.padding(6.dp))
                        }
                    }
                }
            }

            // ③ Ed25519 密钥管理
            GlassSurface(Modifier.fillMaxWidth()) {
                Text("Ed25519 密钥（${keys.size}）", color = GlassTokens.onGlass, fontSize = 13.sp)
                Text("调用 ssh-keygen 生成；私钥以口令加密存应用私有目录，公钥元数据落 keys.tsv。",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                keys.forEach { k ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${k.id} · ${k.comment}", color = GlassTokens.onGlass, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text("删除", color = Color(0xFFFF8A80), fontSize = 11.sp,
                            modifier = Modifier.clickable { store.removeKey(k.id); keys = store.keys() }.padding(6.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
                SshField(newKeyName, { newKeyName = it }, "密钥 id（留空自动生成）", "密钥 id")
                Spacer(Modifier.height(4.dp))
                SshField(newKeyPass, { newKeyPass = it }, "私钥口令", "私钥口令")
                Spacer(Modifier.height(8.dp))
                GlassButton("生成 Ed25519 密钥") { createKey() }
            }
        }
    }

    // 首次信任 / 密钥变更确认
    pendingTrust?.let { prompt ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingTrust = null },
            title = {
                Text(if (prompt.decision is TrustDecision.Changed) "主机密钥已变更！" else "首次连接信任确认")
            },
            text = {
                Column {
                    Text("主机：${prompt.host.hostname}:${prompt.host.port}")
                    Text("密钥类型：${prompt.keyType}")
                    Text("指纹：${prompt.fingerprint}", color = GlassTokens.onGlass)
                    if (prompt.decision is TrustDecision.Changed) {
                        Text("原指纹：${prompt.decision.expected}", color = Color(0xFFFF8A80), fontSize = 12.sp)
                        Text("当前指纹：${prompt.decision.actual}", color = Color(0xFFFF8A80), fontSize = 12.sp)
                        Text("请通过带外渠道核对；确认后将覆盖旧记录。", color = GlassTokens.onGlassDim, fontSize = 11.sp)
                    } else {
                        Text("请核对指纹无误后信任。信任后写入 known_hosts，后续严格校验。",
                            color = GlassTokens.onGlassDim, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = {
                GlassButton("信任并连接", filled = true) {
                    if (store.trust(prompt.host.hostname, prompt.keyType, prompt.blob)) {
                        val forwards = store.forwards(prompt.host.id)
                        onConnect(prompt.host,
                            SshCommand.build(prompt.host, store.opensshKnownFile, store.keyDir, forwards, strict = true))
                        message = "已记录指纹并连接"
                    } else message = "信任记录写入失败"
                    pendingTrust = null
                }
            },
            dismissButton = { GlassButton("取消") { pendingTrust = null } },
        )
    }
}

private data class TrustPrompt(
    val host: SshHost,
    val keyType: String,
    val blob: String,
    val fingerprint: String,
    val decision: TrustDecision,
)

private data class ScanResult(val keyType: String, val blob: String)

/** 调用系统 ssh-keyscan 取真实主机公钥（无 native 依赖；失败由调用方明确降级）。 */
private fun keyScan(host: SshHost): ScanResult? = try {
    val p = ProcessBuilder(
        "ssh-keyscan", "-T", "5", "-t", "ed25519", "-p", host.port.toString(), host.hostname,
    ).redirectErrorStream(true).start()
    val text = String(p.inputStream.use { it.readBytes() }, Charsets.UTF_8)
    if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); null }
    else text.lineSequence()
        .map { it.trim() }
        .firstNotNullOfOrNull { line ->
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 3 && parts[1].startsWith("ssh-") && parts[2].length > 20) {
                ScanResult(parts[1], parts[2])
            } else null
        }
} catch (_: Exception) {
    null
}

@Composable
private fun SshField(value: String, onValueChange: (String) -> Unit, hint: String, label: String) {
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, GlassTokens.stroke, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .semantics { contentDescription = label },
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = GlassTokens.onGlass, fontSize = 12.sp),
            decorationBox = { inner -> if (value.isEmpty()) Text(hint, color = GlassTokens.onGlassDim, fontSize = 11.sp); inner() },
        )
    }
}
