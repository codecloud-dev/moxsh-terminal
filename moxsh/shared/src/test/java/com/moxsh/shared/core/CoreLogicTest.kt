package com.moxsh.shared.core

import java.io.File

/**
 * M7 P0/P1/P2 核心逻辑的 JVM 自测（零框架，main 直接跑）。
 * 用 scripts/run-core-logic-tests.sh 编译并运行。
 */

private var pass = 0
private var fail = 0

private fun check(cond: Boolean, label: String) {
    if (cond) {
        pass++
        println("  ✓ $label")
    } else {
        fail++
        System.err.println("  ✗ $label")
    }
}

private fun tmp(tag: String): File =
    File(System.getProperty("java.io.tmpdir"), "moxsh-core-$tag-${System.nanoTime()}").also { it.mkdirs() }

private fun snap(id: Long, title: String, group: String = "") = SessionSnapshot(
    id = id, title = title, command = "/bin/sh", cols = 80, rows = 24, group = group,
)

fun main() {
    println("=== P0 会话持久化 / 增量刷新 / 令牌续期 ===")
    run {
        val text = FlatJson.obj(mapOf("q" to "a\"b\\c\n中", "n" to "42"))
        val parsed = FlatJson.parseObj(text)
        check(parsed?.get("q") == "a\"b\\c\n中" && parsed?.get("n") == "42", "FlatJson 转义往返")

        val dir = tmp("sessions")
        val store = SessionStore(dir)
        check(store.snapshot().isEmpty(), "空目录加载为空")
        val a = snap(1, "alpha", "工作")
        check(store.upsert(a), "首次写入落盘")
        check(!store.upsert(a), "无变化不落盘")
        val delta = store.diff(listOf(a, snap(2, "beta")))
        check(delta.added.size == 1 && delta.updated.isEmpty() && delta.removed.isEmpty(), "diff 识别新增")
        check(store.apply(delta), "应用增量落盘")
        check(SessionStore(dir).snapshot().size == 2, "新实例读到落盘数据")
        check(store.remove(1), "删除会话")
        check(SessionStore(dir).get(1) == null, "删除后重载为空")

        var now = 1_000_000L
        val keeper = TokenKeeper(nowMs = { now }, refreshSkewMs = 1_000L)
        keeper.install("tok", 1_010_000L)
        check(!keeper.shouldRefresh() && !keeper.isExpired(), "未进续期窗口")
        now = 1_009_500L
        check(keeper.shouldRefresh(), "进入静默续期窗口")
        check(keeper.renew { "newtok" to 2_000_000L }, "静默续期成功")
        check(keeper.current() == "newtok", "新令牌生效")
        now = 2_000_000L
        check(keeper.isExpired(), "到期判定")
        check(!keeper.renew { error("不应被调用") to 0L }, "续期异常不抛出")
    }

    println("=== P0 凭据保险箱 / 双因素解锁 ===")
    run {
        val attrs = mapOf("fingerprint" to "ro.build.fp", "serial" to "abc123")
        val fp = DeviceFingerprint.derive(attrs)
        check(fp.length == 16 && DeviceFingerprint.matches(fp, attrs), "设备指纹稳定")
        check(!DeviceFingerprint.matches(fp, attrs + ("serial" to "changed")), "设备属性变化即失配")

        val aead = Sha256XorAeadForTest()
        val file = File(tmp("vault"), "vault.bin")
        val vault = CredentialVault(file, aead, iterations = 1_000)
        val payload = "payload-for-vault-test".toByteArray()
        check(vault.seal(payload, attrs, "pass".toByteArray()), "封存成功")
        check(!vault.isUnlocked(), "封存后默认锁定")
        check(vault.unlock(attrs + ("serial" to "other"), "pass".toByteArray()) == UnlockResult.WRONG_DEVICE, "错误设备拒绝")
        check(vault.unlock(attrs, "wrong".toByteArray()) == UnlockResult.WRONG_PASSPHRASE, "错误口令拒绝")
        check(vault.unlock(attrs, "pass".toByteArray()) == UnlockResult.SUCCESS, "双因素解锁成功")
        check(vault.peek()?.contentEquals(payload) == true, "解出明文一致")
        vault.lock()
        check(!vault.isUnlocked() && vault.peek() == null, "锁定清零明文")
        val env = vault.exportEnvelope()
        check(env != null, "导出封包")
        val v2 = CredentialVault(File(tmp("vault2"), "v.bin"), aead, 1_000)
        check(v2.importEnvelope(env!!), "导入封包")
        check(v2.unlock(attrs, "pass".toByteArray()) == UnlockResult.SUCCESS, "导入后可解锁")
        check(!v2.importEnvelope("not-base64!"), "非法封包拒绝")
    }

    println("=== P1 全局命令面板 ===")
    run {
        check(Fuzzy.match("ns", "new session") != null, "模糊子序列命中")
        check(Fuzzy.match("zz", "new session") == null, "不匹配返回 null")
        val palette = CommandPalette(
            listOf(
                PaletteEntry("s1", "开发机", PaletteKind.SESSION),
                PaletteEntry("d1", "debian", PaletteKind.DISTRO),
                PaletteEntry("c1", "清理缓存", PaletteKind.COMMAND),
            )
        )
        check(palette.search("开")[0].entry.id == "s1", "搜索按得分排序")
        check(palette.resolve("!  ls -la") == PaletteAction.Passthrough("ls -la"), "! 直通 shell")
        check(palette.resolve("/clear") == PaletteAction.Clear, "/clear 内置动作")
        check(palette.resolve("/compact") == PaletteAction.Compact, "/compact 内置动作")
        check(palette.resolve("s1") is PaletteAction.Launch, "精确 id 命中")
        check(palette.resolve("不存在") == PaletteAction.None, "无命中返回 None")
    }

    println("=== P1 多会话管理 ===")
    run {
        val reg = SessionRegistry(maxHistory = 3)
        check(reg.register(1, "主会话", "工作", "/bin/sh"), "注册会话")
        check(reg.register(2, "从会话", "工作"), "注册第二会话")
        check(!reg.register(1, "重复"), "重复 id 拒绝")
        check(reg.rename(1, "改名"), "重命名")
        check(reg.moveToGroup(2, "个人"), "分组移动")
        check(reg.groups() == listOf("个人", "工作"), "分组列表")
        reg.setCommon("theme", "dark")
        reg.setContext(1, "theme", "light")
        reg.setContext(1, "cwd", "/home")
        check(reg.effectiveContext(1)["theme"] == "light", "会话级覆盖公共上下文")
        check(reg.effectiveContext(2)["theme"] == "dark", "公共上下文注入其它会话")
        check(reg.context(2).isEmpty(), "会话上下文互相独立")
        repeat(5) { reg.appendLine(1, "line$it") }
        check(reg.history(1) == listOf("line2", "line3", "line4"), "断线历史按上限截断")
        check(reg.remove(1) && reg.get(1) == null, "删除会话")
    }

    println("=== P1 配置跨端同步 ===")
    run {
        val b = SyncBundle(
            sessions = listOf(snap(1, "s"), snap(2, "t")),
            theme = mapOf("background" to "#000000"), mirrors = listOf("aliyun"),
            shortcuts = mapOf("ctrl+k" to "palette"), revisedAt = 100L, device = "phone",
        )
        val text = BundleCodec.encode(b)
        check(BundleCodec.decode(text) == b, "bundle 编解码往返")
        val f = File(tmp("sync"), "cfg.txt")
        val transport = LocalSyncTransport(f)
        check(transport.push(b), "本地传输写入")
        check(transport.pull() == b, "本地传输读取")

        val sync = ConfigSync(transport, "phone", nowMs = { 200L })
        sync.update(sessions = listOf(snap(9, "new")))
        val merged = sync.sync()
        check(merged.sessions.first().id == 9L, "本地较新时保留本地并推送")
        val sync2 = ConfigSync(transport, "tablet", nowMs = { 10L })
        sync2.update(sessions = listOf(snap(1, "old")))
        check(sync2.sync().sessions.first().id == 9L, "远端较新时接受远端")
    }

    println("=== P2 折叠屏 / 外观 / 无障碍 ===")
    run {
        val state = PaneState(split = true, primaryId = 1, secondaryId = 2, ratio = 0.3f)
        val store = LayoutStore(File(tmp("layout"), "pane.json"))
        check(store.save(state), "分栏状态落盘")
        check(store.load() == state, "分栏状态重载")
        val folded = store.onFoldChanged(state, folded = true)
        check(!folded.split && folded.secondaryId == 2L, "折叠退单栏但记住副会话")
        val unfolded = store.onFoldChanged(folded, folded = false)
        check(unfolded.split && unfolded.ratio == 0.3f, "展开恢复分栏与比例")

        val theme = ThemeBundle.fromJson("""{"background":"#101010","foreground":"#eeeeee","bad":"oops"}""")
        check(theme != null && theme.colors.size == 2 && "bad" !in theme.colors, "配色 JSON 校验与白名单")
        check(ThemeBundle.fromJson("""{"background":"red"}""") == null, "非法颜色值拒绝")
        check(FontImport.sniff("OTTO\u0000".toByteArray()) == FontKind.OTF, "OTF 魔数识别")
        check(FontImport.sniff(byteArrayOf(0, 1, 0, 0)) == FontKind.TTF, "TTF 魔数识别")
        check(FontImport.sniff("RIFF".toByteArray()) == null, "非字体拒绝")

        val prefs = AccessibilityPrefs(reducedMotion = true, highContrast = true, locale = "en")
        check(AccessibilityPrefs.fromFields(prefs.toFields()) == prefs, "无障碍偏好往返")
        check(Strings.get("sessions", "zh") == "会话" && Strings.get("sessions", "en") == "Sessions", "中英文切换")
    }

    println("=== UI 入口依赖的新核心逻辑（保险箱多凭据 / 织物守卫 / SSH 契约）===")
    run {
        // 生产 AEAD（AES-256-GCM）经 CredentialVault 真实封包往返
        val attrs = mapOf("model" to "test-device", "fp" to "buildfp")
        val aead = AesGcmAead()
        val dir = tmp("vaultstore")
        val store = VaultStore(File(dir, "v.bin"), aead, attrs, iterations = 1_000)
        check(store.verify("x") == UnlockResult.NO_VAULT, "空保险箱解锁返回 NO_VAULT")
        check(store.create("pass") is VaultOutcome.Ok, "创建保险箱")
        check(store.verify("pass") == UnlockResult.SUCCESS, "双因素正确解锁")
        check(store.verify("wrong") == UnlockResult.WRONG_PASSPHRASE, "错误口令拒绝")
        val wrongDevice = VaultStore(File(dir, "v.bin"), aead, mapOf("model" to "other"), 1_000)
        check(wrongDevice.verify("pass") == UnlockResult.WRONG_DEVICE, "异设备拒绝")
        check(store.add("pass", CredentialRecord("a", "GitHub", "u", "s3cret")) is VaultOutcome.Ok, "新增凭据")
        check(store.add("pass", CredentialRecord("b", "服务器", "root", "pw")) is VaultOutcome.Ok, "新增第二条")
        val listed = store.list("pass")
        check(listed is VaultOutcome.Ok && listed.value.size == 2, "列出两条凭据")
        check(store.remove("pass", "a") is VaultOutcome.Ok, "删除凭据")
        val after = store.list("pass")
        check(after is VaultOutcome.Ok && after.value.size == 1 && after.value[0].id == "b", "删除结果落盘")
        check(store.exportEnvelope() != null, "导出封包")
    }
    run {
        // dsh 式：唯一不可替换的是官方市场；kernel.* / 官方 bundle 插槽均可被第三方替换。
        check(FabricProtocol.isReservedId("market.official"), "官方市场为保留 id")
        check(!FabricProtocol.isReservedId("kernel.renderer"), "kernel.* 不再是保留 id（官方功能可替换）")
        check(FabricProtocol.isReservedSlot("provider:market.official"), "官方市场信任锚插槽保留")
        check(!FabricProtocol.isReservedSlot("renderer:gpu"), "官方渲染器插槽可替换")
        check(!FabricProtocol.isReservedSlot("command:clear"), "官方命令插槽可替换")
        check(FabricProtocol.validateThirdParty("weather.py", emptyList()).isEmpty(), "第三方清单允许")
        check(FabricProtocol.validateThirdParty("market.evil", emptyList()) == "ERR_RESERVED_SLOT", "伪造官方 id 拒绝")
        check(FabricProtocol.validateThirdParty("kernel.tool", emptyList()).isEmpty(), "kernel.* id 现在允许第三方使用")
        check(FabricProtocol.validateThirdParty("x", listOf("renderer:gpu")).isEmpty(), "替换官方 bundle 插槽允许")
        check(FabricProtocol.validateThirdParty("x", listOf("provider:market.official")) == "ERR_RESERVED_SLOT", "替换官方市场拒绝")
        check(FabricProtocol.immutableSlot("market.official"), "官方市场 UI 灰化")
        check(!FabricProtocol.immutableSlot("kernel.renderer"), "官方功能 UI 不灰化（可替换）")
        check(FabricProtocol.slotKey("ui", "settings", "settings") == "ui:settings", "UI 槽位键")
    }
    run {
        // 用固定 blob 验证 SHA-256 指纹格式（与 Rust ssh.rs 同算法）
        val blob = java.util.Base64.getEncoder().encodeToString("ssh-key-test-blob".toByteArray())
        val fp = SshCrypto.fingerprint(blob)
        check(fp != null && fp.startsWith("SHA256:") && fp.count { it == ':' } == 32, "主机指纹格式")
        check(SshCrypto.decision(emptyList(), "example.com", "ssh-ed25519", blob) is TrustDecision.New, "首次连接为 New")
        val known = KnownHost("example.com", "ssh-ed25519", blob, fp!!)
        check(SshCrypto.decision(listOf(known), "example.com", "ssh-ed25519", blob) is TrustDecision.Trusted, "同指纹已信任")
        val changed = SshCrypto.decision(listOf(known), "example.com", "ssh-ed25519",
            java.util.Base64.getEncoder().encodeToString("other-key".toByteArray()))
        check(changed is TrustDecision.Changed && changed.expected == fp, "密钥变更告警")

        val dir = tmp("ssh")
        val store = SshStore(dir)
        val host = SshHost("prod", "生产机", "example.com", 2222, "deploy", "ed1")
        check(host.valid() && store.addHost(host), "新增 SSH 主机")
        check(store.hosts().single() == host, "主机往返")
        check(store.addForward(ForwardRule("prod:web", ForwardKind.LOCAL, "127.0.0.1", 8080, "127.0.0.1", 80)), "新增本地转发")
        check(store.addForward(ForwardRule("prod:socks", ForwardKind.DYNAMIC, "127.0.0.1", 1080)), "新增动态转发")
        check(store.forwards("prod").size == 2 && store.forwards("other").isEmpty(), "转发按主机分组")
        check(store.trust("example.com", "ssh-ed25519", blob) && store.opensshKnownFile.exists(), "首次信任落盘双格式")
        val cmd = SshCommand.build(host, store.opensshKnownFile, store.keyDir, store.forwards("prod"))
        check(cmd.contains("StrictHostKeyChecking=yes") && cmd.contains("-L") && cmd.contains("-D") && cmd.contains("2222"), "连接命令含转发与严格校验")
    }

    println("=== 结果：$pass passed, $fail failed ===")
    if (fail > 0) System.exit(1)
}
