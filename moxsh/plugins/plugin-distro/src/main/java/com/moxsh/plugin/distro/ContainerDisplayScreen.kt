package com.moxsh.plugin.distro

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 容器画面显示（副旗舰 proot 引擎的画面通道，非管理界面）。
 *
 * 把 moxsh-proot 容器内部运行的图形桌面（XFCE / LXQt / KDE / MATE）以画面形式
 * 显示到终端 App 内嵌视图。画面源是容器内的 noVNC 服务（websockify），
 * WebView 打开 vnc.html 即可看到并操作容器画面。
 *
 * 为什么用 WebView + noVNC 而不是自研 X11：
 * - 独立 X11 方案长期受黑屏 / 高 DPI / GPU 兼容 / Phantom Process Killer 困扰；
 * - proot 仓库已有可工作的 VNC + noVNC 配方，画面通道天然打通；
 * - WebView 与终端同进程，无跨应用 Intent / 签名耦合，体验更稳。
 *
 * 安全：只连 127.0.0.1，画面不出设备；密码经 [ContainerDisplayConfig] 编码进 URL，
 * 不落盘、不打日志。这里不做外部存储读取、不混用任何 termux 终端内核代码。
 */
@Composable
fun ContainerDisplayScreen(
    port: Int? = null,
    password: String? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var status by remember { mutableStateOf("准备连接容器画面…") }
    var reloadKey by remember { mutableStateOf(0) }

    val url = remember(port, password, reloadKey) {
        ContainerDisplayConfig.buildUrl(port, password, 0)
    }

    Column(modifier.fillMaxSize().background(Color(0xFF0B0E14)).padding(12.dp)) {
        // 顶栏：标题 + 状态 + 重连
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("容器画面", color = Color(0xFFE6EDF3), fontSize = 16.sp)
            Spacer(Modifier.width(10.dp))
            Text(status, color = Color(0xFF8B949E), fontSize = 11.sp, modifier = Modifier.weight(1f))
            Button(onClick = { reloadKey++ }) { Text("重连", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "来源：容器内 noVNC · 127.0.0.1 · 仅本机可见",
            color = Color(0xFF6E7681),
            fontSize = 10.sp,
        )
        Spacer(Modifier.height(8.dp))

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black),
        ) {
            key(reloadKey) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        WebView(context).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            configureForContainerDisplay()
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, u: String?) {
                                    status = "容器画面已连接"
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?,
                                ) {
                                    status = "连接失败：请先启动容器内 VNC / noVNC 配方"
                                }
                            }
                            webChromeClient = WebChromeClient()
                            loadUrl(url)
                        }
                    },
                    update = { view -> view.loadUrl(url) },
                )
            }
        }
    }
}

/** WebView 最小安全配置：JS 开启（noVNC 需要），禁外部存储、禁文件访问。 */
@SuppressLint("SetJavaScriptEnabled")
private fun WebView.configureForContainerDisplay() {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        // noVNC 用 WebSocket 连本地 VNC 桥；媒体播放用于可选音频转发。
        mediaPlaybackRequiresUserGesture = false
        allowFileAccess = false
        allowContentAccess = false
        setGeolocationEnabled(false)
        cacheMode = WebSettings.LOAD_NO_CACHE
        useWideViewPort = true
        loadWithOverviewMode = true
    }
    setBackgroundColor(AndroidColor.BLACK)
}

/**
 * 容器画面显示的注册契约（画面通道，非管理界面）。
 * 宿主加载后在玻璃插件面板出现「容器画面」入口卡片。
 */
object ContainerDisplayPluginContract : com.moxsh.plugin.core.PluginContract {
    override val id: String = "distro.container-display"

    @Composable
    override fun GlassContent(host: com.moxsh.plugin.core.PluginHost) {
        var open by remember { mutableStateOf(false) }
        if (open) {
            ContainerDisplayScreen(modifier = Modifier.fillMaxSize())
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF161B22))
                    .padding(14.dp)
            ) {
                Text("容器画面", color = Color(0xFFE6EDF3), fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text(
                    "在终端 App 内显示 moxsh-proot 容器里的图形桌面（XFCE/LXQt/KDE/MATE）。"
                        + "需先在容器运行 VNC + noVNC 配方。",
                    color = Color(0xFF8B949E),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(10.dp))
                Button(onClick = { open = true }) { Text("打开容器画面") }
            }
        }
    }

    fun register(host: com.moxsh.plugin.core.PluginHost) = host.load(this)
}
