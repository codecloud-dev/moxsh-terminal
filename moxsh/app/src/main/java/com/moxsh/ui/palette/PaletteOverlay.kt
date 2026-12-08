package com.moxsh.ui.palette

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.shared.core.CommandPalette
import com.moxsh.shared.core.PaletteAction
import com.moxsh.shared.core.PaletteEntry
import com.moxsh.shared.core.PaletteKind
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import com.moxsh.ui.session.MoxSession

/**
 * 全局命令面板覆盖层（P1）：接 [CommandPalette] 的模糊搜索与输入解析。
 *
 *  - `!cmd` 直通当前会话 shell；
 *  - `/clear` 清屏、`/compact` 清屏+回滚区（标准 ANSI 序列，真实生效）；
 *  - 会话 / 动作 / 常用命令走模糊搜索，↑↓ 选择、Enter 执行、Esc 关闭。
 * 入口：MainActivity 根 Box 的 Ctrl+K 全局快捷键，或设置页按钮。
 */
@Composable
fun PaletteOverlay(
    sessions: List<MoxSession>,
    onDismiss: () -> Unit,
    onPassthrough: (String) -> Unit,
    onClear: () -> Unit,
    onCompact: () -> Unit,
    onLaunch: (PaletteEntry) -> Unit,
) {
    val palette = remember { CommandPalette() }
    LaunchedEffect(sessions) { palette.update(catalog(sessions)) }

    var input by remember { mutableStateOf("") }
    var selected by remember { mutableIntStateOf(0) }
    val hits = remember(input) {
        if (input.isBlank()) emptyList() else palette.search(input, limit = 12)
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    fun execute(entry: PaletteEntry) {
        when (val action = palette.resolve(entry.id)) {
            is PaletteAction.Passthrough -> onPassthrough(action.command)
            PaletteAction.Clear -> onClear()
            PaletteAction.Compact -> onCompact()
            is PaletteAction.Launch -> onLaunch(action.entry)
            PaletteAction.None -> onLaunch(entry)
        }
    }

    fun submit() {
        when (val action = palette.resolve(input)) {
            is PaletteAction.Passthrough -> onPassthrough(action.command)
            PaletteAction.Clear -> onClear()
            PaletteAction.Compact -> onCompact()
            is PaletteAction.Launch -> onLaunch(action.entry)
            PaletteAction.None -> if (hits.isNotEmpty()) execute(hits[selected.coerceAtMost(hits.lastIndex)].entry)
        }
        onDismiss()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { onDismiss() }
            .semantics { contentDescription = "命令面板背景" },
        contentAlignment = Alignment.TopCenter,
    ) {
        GlassSurface(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 64.dp)
                .clickable { }
                .semantics { contentDescription = "命令面板" },
        ) {
            Text("命令面板", color = GlassTokens.onGlass, fontSize = 15.sp)
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(1.dp, GlassTokens.stroke, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .focusRequester(focus)
                    .focusable()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.DirectionUp -> { selected = (selected - 1).coerceAtLeast(0); true }
                            Key.DirectionDown -> { selected = (selected + 1).coerceAtMost(hits.lastIndex.coerceAtLeast(0)); true }
                            Key.Enter, Key.NumPadEnter -> { submit(); true }
                            Key.Escape -> { onDismiss(); true }
                            else -> false
                        }
                    }
                    .semantics { contentDescription = "输入命令或搜索" },
            ) {
                BasicTextField(
                    value = input,
                    onValueChange = { input = it; selected = 0 },
                    singleLine = true,
                    textStyle = TextStyle(color = GlassTokens.onGlass, fontSize = 14.sp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    decorationBox = { inner ->
                        if (input.isEmpty()) Text("输入 !命令 直通 shell，或搜索会话/动作…", color = GlassTokens.onGlassDim, fontSize = 13.sp)
                        inner()
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
            if (input.isBlank()) {
                Text(
                    "! 直通 shell · /clear 清屏 · /compact 清理回滚区 · Ctrl+K 打开",
                    color = GlassTokens.onGlassDim, fontSize = 11.sp,
                )
            } else if (hits.isEmpty()) {
                Text("无匹配。可用 ! 后接任意命令直通 shell。", color = GlassTokens.onGlassDim, fontSize = 12.sp)
            } else {
                LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(hits) { index, hit ->
                        val active = index == selected
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Color.White.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f))
                                .clickable { execute(hit.entry); onDismiss() }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                when (hit.entry.kind) {
                                    PaletteKind.SESSION -> "会话"
                                    PaletteKind.COMMAND -> "命令"
                                    PaletteKind.DISTRO -> "发行版"
                                    PaletteKind.ACTION -> "动作"
                                },
                                color = GlassTokens.onGlassDim, fontSize = 10.sp,
                                modifier = Modifier.width(40.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(hit.entry.label, color = GlassTokens.onGlass, fontSize = 13.sp)
                                if (hit.entry.hint.isNotBlank()) {
                                    Text(hit.entry.hint, color = GlassTokens.onGlassDim, fontSize = 10.sp)
                                }
                            }
                            Text("${hit.score}", color = GlassTokens.onGlassDim, fontSize = 10.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun catalog(sessions: List<MoxSession>): List<PaletteEntry> =
    sessions.map { PaletteEntry("session:${it.id}", it.name, PaletteKind.SESSION, it.cwd) } +
        listOf(
            PaletteEntry("/clear", "/clear", PaletteKind.ACTION, "清屏"),
            PaletteEntry("/compact", "/compact", PaletteKind.ACTION, "清理回滚区"),
            PaletteEntry("!pwd", "!pwd", PaletteKind.COMMAND, "显示当前目录（! 直通 shell）"),
            PaletteEntry("!ls", "!ls", PaletteKind.COMMAND, "列出文件（! 直通 shell）"),
        )
