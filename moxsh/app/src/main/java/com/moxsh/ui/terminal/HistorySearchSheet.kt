package com.moxsh.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.moxsh.cloud.FuzzyHistory
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens

/**
 * Ctrl-R 命令历史模糊搜索面板（文心 full1:760）。
 *
 * 交互对齐 fzf / bash reverse-search：
 *  - 空查询显示最近命令（倒序），输入后按子序列评分排序；
 *  - ↑/↓ 移动选中，Enter 直接执行并回填 PTY，Esc / 点外部关闭；
 *  - 命中字符高亮，选中的整行有玻璃底色。
 *
 * 数据源由调用方传入（[CommandHistoryStore.allHistory]），本组件不碰存储与网络。
 */
@Composable
internal fun HistorySearchSheet(
    history: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }

    val matches = remember(query, history) {
        val all = history.asReversed().distinct()
        if (query.isBlank()) {
            all.take(20).mapIndexed { i, v -> FuzzyHistory.Match(v, -i, emptyList()) }
        } else {
            FuzzyHistory.search(history, query, limit = 20)
        }
    }

    fun pick(index: Int) {
        matches.getOrNull(index)?.value?.let(onPick)
    }

    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss) {
        GlassSurface(Modifier.fillMaxWidth().padding(16.dp)) {
            androidx.compose.material3.Text(
                text = "Ctrl-R 命令历史",
                color = GlassTokens.onGlass,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            BasicTextField(
                value = query,
                onValueChange = { query = it; selected = 0 },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.DirectionUp -> {
                                selected = (selected - 1).coerceAtLeast(0); true
                            }
                            Key.DirectionDown -> {
                                selected = (selected + 1).coerceAtMost(matches.lastIndex.coerceAtLeast(0)); true
                            }
                            Key.Enter, Key.NumPadEnter -> { pick(selected); true }
                            Key.Escape -> { onDismiss(); true }
                            else -> false
                        }
                    },
                textStyle = TextStyle(color = GlassTokens.onGlass, fontSize = 14.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { pick(selected) }),
                singleLine = true,
                maxLines = 1,
            )
            Spacer(Modifier.height(6.dp))
            androidx.compose.material3.Text(
                text = "↑↓ 选择 · Enter 执行 · Esc 关闭",
                color = GlassTokens.onGlassDim,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.heightIn(max = 360.dp).fillMaxWidth()) {
                itemsIndexed(matches) { index, match ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { pick(index) }
                            .background(
                                if (index == selected) Color.White.copy(alpha = 0.14f)
                                else Color.Transparent
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        androidx.compose.material3.Text(
                            text = highlight(match.value, match.positions),
                            color = if (index == selected) GlassTokens.onGlass else GlassTokens.onGlassDim,
                            fontSize = 13.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** 把命中的字符下标高亮；positions 为空时原样返回。 */
private fun highlight(value: String, positions: List<Int>): AnnotatedString {
    if (positions.isEmpty()) return AnnotatedString(value)
    val marked = positions.toSet()
    return buildAnnotatedString {
        value.forEachIndexed { i, ch ->
            if (i in marked) {
                withStyle(SpanStyle(color = Color(0xFF8AE234), fontWeight = FontWeight.Bold)) {
                    append(ch)
                }
            } else {
                append(ch)
            }
        }
    }
}
