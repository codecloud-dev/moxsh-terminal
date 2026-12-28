plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// 与 app/build.gradle.kts 同一坑（曾由 3fd6d46 修复）：Gradle Kotlin DSL 脚本里写
// 全限定名 java.util.Properties 会因根标识符 java 解析失败报 "Unresolved reference: util"
// （连带 load 也 unresolved，见 plugin-store 历史 CI 事故 #63~#83）。必须显式 import。
import java.util.Properties

// 商店验签公钥：生产值经 CI 注入（环境变量 MOX_STORE_PUBLIC_KEY 或本地
// local.properties 的同名项）。公钥是公开值，签名私钥不进入仓库与 APK；
// 未注入时 debug / 本地编译验证回退为开发期公钥。
val localProps =
    Properties().apply {
        val f = project.rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
// 验签公钥（CI 环境变量 > 本地 local.properties）；为空表示未配置。
val rawPublicKey: String? =
    System.getenv("MOX_STORE_PUBLIC_KEY")
        ?: localProps.getProperty("MOX_STORE_PUBLIC_KEY")
// 开发期公钥：仅 debug / 编译验证允许回退，release 产物要求显式注入（见末尾守卫）。
val DEV_PUBLIC_KEY = "2152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097960e069881db12"
// 商店云源基址：环境变量 / local.properties 覆盖，缺省为公开域名。
val storeBaseUrl: String = (
    System.getenv("MOX_STORE_BASE_URL")
        ?: localProps.getProperty("MOX_STORE_BASE_URL")
        ?: "https://store.moxsh.app/v1"
    ).trim().trimEnd('/')

android {
    namespace = "com.moxsh.plugin.store"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
        // debug / 未配置时回退开发公钥；release 产物会在末尾守卫处直接构建失败。
        val storePublicKey = rawPublicKey ?: DEV_PUBLIC_KEY
        buildConfigField("String", "MOX_STORE_PUBLIC_KEY", "\"$storePublicKey\"")
        buildConfigField("String", "MOX_STORE_BASE_URL", "\"$storeBaseUrl\"")
    }

    buildTypes {
        release {
            // 这里不再做密钥检查。Gradle 配置阶段会评估所有 buildType，
            // 旧实现在此处 throw，会让 assembleDebug / fork PR 的编译验证也失败
            // （2026-11-11 全仓审计发现的假阴性：5 个 Dependabot PR 全挂在这）。
            // P0 守卫移到文件末尾的 task 执行期，任何真正产出 release 产物的
            // task 都绕不过，安全性不削弱。
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        // BuildConfig 字段（验签公钥 / 商店基址）走 buildConfigField 注入，必须显式开特性
        // （AGP 8 默认关闭，漏开报 "defaultConfig contains custom BuildConfig
        // fields, but the feature is disabled"）
        buildConfig = true
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.15" }
}

// P0 fail-closed 守卫（2026-11-11 二次修复）：
// 未注入 MOX_STORE_PUBLIC_KEY 时，禁止产出任何 release 变体产物，防止开发期
// 公钥被打进对外分发的包。检查放在 task 执行期（doFirst）而非配置期：
//   · gradle clean assembleDebug                  → 不触发，编译验证可正常跑
//   · gradle assembleRelease / bundleRelease / build → 触发，立即失败
// 这样既不削弱安全，也不再让 Dependabot / fork PR 的 debug 编译假失败。
if (rawPublicKey.isNullOrBlank()) {
    tasks.configureEach {
        if (name.startsWith("assembleRelease") ||
            name.startsWith("bundleRelease") ||
            name.startsWith("publishRelease")
        ) {
            doFirst {
                throw GradleException(
                    "MOX_STORE_PUBLIC_KEY 未配置：release 产物禁止回退到开发期公钥。" +
                        "请在 CI 环境变量或 local.properties 设置 MOX_STORE_PUBLIC_KEY" +
                        "（Ed25519 公钥，64 位 hex）后再打 release 包。",
                )
            }
        }
    }
}

dependencies {
    // 复用主 app 共享层（MoxPackage：.mox 验签/解压 native 封装）
    implementation(project(":shared"))
    // 插件织物真实运行时：TerminalCore 暴露 moxsh_fabric_* JNI，外部语言插件由
    // Rust 内核拉起并握手。terminal-core 无 project 依赖，加此边不成环。
    implementation(project(":terminal-core"))
    // 复用全局液态玻璃组件库（GlassSurface/GlassTokens/...）
    implementation(project(":ui"))
    // 通过原生插件框架注册（D5 体系②，照 plugin-distro 模式）
    implementation(project(":plugins:plugin-core"))
    implementation("androidx.compose.ui:ui:1.6.8")
    implementation("androidx.compose.material3:material3:1.2.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    // 协程（StoreApi 的 suspend 调用与界面 scope）
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
