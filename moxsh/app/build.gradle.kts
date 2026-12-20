plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Gradle Kotlin DSL 脚本里直接写 `java.util.Properties` / `java.net.URL` 这类限定名，
// 在部分 Gradle 版本的脚本编译环境下会因根标识符 `java` 解析失败而报
// "Unresolved reference: util / net"（连带类型推断失败导致 `load` 也 unresolved）。
// 改用显式 import：由编译器从 classpath 直接解析类型，规避该问题。
import java.util.Properties
import java.security.MessageDigest
import org.gradle.api.GradleException

// 读取 local.properties（已被 .gitignore 忽略，不进 git）注入 GitHub client_id
// 设备流（Device Flow）只需 client_id，无需任何 client_secret / private key
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.moxsh"
    // Google Play 自 2025-11-01 强制 targetSdk 35+ 且支持 16KB 页；compileSdk 与
    // targetSdk 保持一致，避免 AGP「target > compile」告警与 lint NewApi 误报。
    // （16KB 页兼容的落点在 native 链接参数，见 terminal-core/build.rs 的
    //  -Wl,-z,max-page-size=16384；AGP 8.5 对 compileSdk 35 的「tested up to 34」
    //  提示由 gradle.properties 的 android.suppressUnsupportedCompileSdk=35 收口。）
    compileSdk = 35

    defaultConfig {
        applicationId = "com.moxsh"
        minSdk = 28
        // targetSdk 35（Play 16KB 合规要求）。
        // Android 10+（API 29+）对 app 私有目录写出文件施加 W^X/noexec：因此自研 bootstrap
        // 的可执行核心（静态 busybox）随 APK 以 native lib 形式打包、由系统从 APK mmap 加载，
        // 不依赖"写盘后 exec"（见 BootstrapInstaller 与 scripts/bootstrap/build-bootstrap.sh）。
        // 1.3.0 已完成该运行时改造，彻底规避私有目录 noexec，无需降低 targetSdk。
        targetSdk = 35
        // 版本追加第四段 4 位小数（大改仓记 .0100，按改动规模分级，历史版本不回退）。
        // Android versionName 为自由字符串，允许四段；versionCode 是单调整数，仅 +1。
        versionCode = 74
        versionName = "1.3.0.0100"

        // GitHub 登录 client_id（设备流）：来自 local.properties，公开安全，
        // 不写死、不提交 git。仅此一个值进 APK，且本就可公开。
        val clientId = localProps.getProperty("github_client_id")
            ?: "REPLACE_WITH_YOUR_GITHUB_OAUTH_CLIENT_ID"
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$clientId\"")

        // 邮箱验证服务基址：来自 local.properties。
        // 仅服务【地址】，属公开信息；邮箱授权码绝不在此注入、绝不进 APK，
        // 它只能配置在服务端环境变量中。
        val emailApiBase = localProps.getProperty("email_api_base")
            ?: "REPLACE_WITH_YOUR_MOX_ID_EMAIL_API_BASE"
        buildConfigField("String", "EMAIL_API_BASE", "\"$emailApiBase\"")
    }

    signingConfigs {
        // 统一显式声明全部 APK 签名方案（AGP 8+ DSL）：不依赖各 AGP 版本的默认值，
        // 避免「某代默认只开 v2、换机器就少签名块导致装不上」。
        //  - v1：JAR 签名（老设备兜底）
        //  - v2：APK Signature Scheme v2
        //  - v3：v3；且 targetSdk≥33 时 apksigner 在 v3 块内产出 v3.1 分块
        //        （支持签名密钥轮换）——本项目 targetSdk 35 已满足，故 v3/v3.1 全开
        //  - v4：ADB 增量安装所需的 v4（.idsig），需先有 v2/v3（上面已开）
        // v4 仅作用于 API 30+ 的 adb incremental install，其余设备自动忽略，不会崩构建。
        create("release") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = true
            // CI 注入（workflow 的 KEYSTORE_* + Secrets）。只有「文件存在 + 四项凭据齐全」
            // 才算一份可用的正式 keystore；任何缺项都保持空配置，由下方 release 签名校验
            // fail-loud 拦截。绝不让半配置的 signingConfig 静默回退 debug 产出 release 包。
            val ksPath = System.getenv("KEYSTORE_PATH")
            val ksPass = System.getenv("KEYSTORE_PASSWORD")
            val alias = System.getenv("KEY_ALIAS")
            val keyPass = System.getenv("KEY_PASSWORD")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists() &&
                !ksPass.isNullOrBlank() && !alias.isNullOrBlank() && !keyPass.isNullOrBlank()
            ) {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
        // debug 签名也开全部方案：本地 clone 直接 assembleDebug 即可拿到完整签名的可安装包。
        // 注意：debug 配置仅服务 debug 构建；release 构建禁止回退到它（见下方校验）。
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 正式 release 构建必须且只能用 release 签名，不再回退 debug。
            // signingConfigs.release 仅在「文件+四项凭据齐全」时才有 storeFile；
            // 缺凭据时由下方 verifyReleaseSigning 前置任务直接构建失败。
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true // 插件 IPC：对外 AIDL 接口（受 PLUGIN_IPC 权限守卫）
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.15" }

    // 16KB 页兼容：native .so 的 ELF 段对齐由 terminal-core/build.rs 的链接参数
    // -Wl,-z,max-page-size=16384 保证；此处保持既有打包策略（与 extractNativeLibs 及
    // 运行时加载方式相关），不为了 16KB 盲目翻转而引入功能回归。
    packaging { jniLibs.useLegacyPackaging = true }

    lint {
        // targetSdk 已升到 35（Play 16KB 合规），ExpiredTargetSdkVersion 本不会再触发；
        // 仍显式 disable 一道，防止将来 AGP/元数据把 35 误判为过期而阻断构建。
        // 精准关掉这一个检查，不用 abortOnError=false（那会埋掉真问题）。
        // AGP 8.5 的 Lint DSL 接口只有 disable 属性（Set），没有 vararg 方法
        // （方法仅存在于实现类，Groovy 动态派发才可用）——Kotlin DSL 必须用属性形式。
        disable += "ExpiredTargetSdkVersion"
    }
}

// ── release 签名 fail-loud 校验 ────────────────────────────────────────────────
// release buildType 固定引用 signingConfigs.release。若缺 KEYSTORE_* 凭据，其 storeFile
// 为 null，所有 release 打包任务都依赖这个无前置的检查任务，缺凭据立即失败，
// 杜绝产出「名为 release、实为 debug 签名」的 APK。assembleDebug 路径不触发。
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "moxsh"
    description = "release 构建前校验正式签名凭据，缺凭据直接失败，禁止 debug 回退"
    doLast {
        if (android.signingConfigs.getByName("release").storeFile == null) {
            throw GradleException(
                "缺少正式签名凭据：KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD " +
                    "未配置齐全，或 keystore 文件不存在。拒绝用 debug 签名产出 release 包；" +
                    "仅做编译验证请改用 assembleDebug。"
            )
        }
    }
}
tasks.matching { t ->
    t.name == "assembleRelease" || t.name == "bundleRelease" ||
        (t.name.startsWith("assemble") && t.name.endsWith("Release")) ||
        (t.name.startsWith("bundle") && t.name.endsWith("Release"))
}.configureEach {
    dependsOn(verifyReleaseSigning)
}

// ── 自研 bootstrap 运行环境包：纯自研、入库、装机即用、零网络 ──
// 不再从 Termux 官方仓库下载（国内下载失败、com.termux 硬编码、Android 10+ noexec
// 残留等投诉根因）。四个 ABI 的自研包由 scripts/bootstrap/build-bootstrap.sh 构建并
// 直接入库，构建期只做完整性校验，彻底闭环。
// 自研包 = 静态 busybox 核心（约 1.6MB/ABI，比 Termux 官方 30MB 小约 20 倍）
//        + moxsh 自研 etc 配置（国内源优先 + 官方兜底、中文提示符、一键 setup）。
val bootstrapAbis = listOf("aarch64", "arm", "i686", "x86_64")
val bootstrapAssetsDir = file("src/main/assets")

tasks.register("verifyBootstrap") {
    group = "moxsh"
    description = "校验 4 个 ABI 的自研 bootstrap 包齐备且与 SHA-256 清单一致"
    doLast {
        val manifest = File(bootstrapAssetsDir, "bootstrap-sha256.json")
        if (!manifest.exists()) {
            throw GradleException("缺少自研 bootstrap 哈希清单 bootstrap-sha256.json；请先运行 scripts/bootstrap/build-bootstrap.sh")
        }
        // 解析 {"aarch64":"...","arm":"...",...}（正则避免引入 JSON 依赖）
        val text = manifest.readText()
        for (abi in bootstrapAbis) {
            val target = File(bootstrapAssetsDir, "bootstrap-$abi.zip")
            if (!target.exists() || target.length() == 0L) {
                throw GradleException("缺少自研 bootstrap 包 bootstrap-$abi.zip；请运行 scripts/bootstrap/build-bootstrap.sh")
            }
            val m = Regex("\"$abi\"\\s*:\\s*\"([0-9a-fA-F]{64})\"").find(text)
                ?: throw GradleException("bootstrap-sha256.json 缺少 $abi 的摘要")
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(target.readBytes()).joinToString("") { b -> "%02x".format(b) }
            if (!digest.equals(m.groupValues[1], ignoreCase = true)) {
                throw GradleException("bootstrap-$abi.zip 校验失败：期望 ${m.groupValues[1].take(16)}… 实际 ${digest.take(16)}…")
            }
            logger.lifecycle("自研 bootstrap-$abi.zip OK (${target.length() / 1024}KB, sha256=${digest.take(16)}…)")
        }
    }
}

// 每次构建先校验自研包完整性（缺失/损坏直接失败，绝不静默回退到网络下载）
tasks.named("preBuild") { dependsOn("verifyBootstrap") }

dependencies {
    implementation(project(":terminal-core"))
    implementation(project(":shared"))
    implementation(project(":ui"))
    implementation(project(":plugins:plugin-core"))
    implementation(project(":plugins:plugin-float"))
    implementation(project(":plugins:plugin-distro"))
    implementation(project(":plugins:plugin-styling"))
    implementation(project(":plugins:plugin-boot"))
    implementation(project(":plugins:plugin-widget"))
    implementation(project(":plugins:plugin-api"))
    // D16 插件商店 + D18 AI Agent（plugin-ai 目录由另一 agent 实现，此处仅依赖占位）
    implementation(project(":plugins:plugin-store"))
    implementation(project(":plugins:plugin-ai"))

    implementation("androidx.compose.ui:ui:1.6.8")
    implementation("androidx.compose.material3:material3:1.2.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    // GitHub 登录会话的安全本地存储（基于 Android Keystore 的 AES-256）
    implementation("androidx.security:security-crypto:1.1.0")
    // Custom Tabs：用系统浏览器内核打开设备流的验证页（最安全、可见网址）
    implementation("androidx.browser:browser:1.8.0")
}
