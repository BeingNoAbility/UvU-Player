package io.github.beingnoability.uvuplayer.ui.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

private data class DanmakuMatchMethodUi(
    val method: DanmakuMatchMethod,
    val title: String,
    val description: String,
)

private val danmakuMatchMethodUis = listOf(
    DanmakuMatchMethodUi(
        DanmakuMatchMethod.TMDB_DATABASE,
        "TMDB 身份",
        "外部上下文传入的 TMDB ID",
    ),
    DanmakuMatchMethodUi(
        DanmakuMatchMethod.TMDB_PATH,
        "TMDB 路径标记",
        "从文件路径或链接正则提取 TMDB ID",
    ),
    DanmakuMatchMethodUi(
        DanmakuMatchMethod.HASH,
        "文件哈希",
        "前 16MB MD5 + 文件大小",
    ),
)

@Composable
fun DanmakuMatchOrderList(
    current: List<DanmakuMatchMethod>,
    onChange: (List<DanmakuMatchMethod>) -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = rememberIsTvDevice(),
) {
    val known = danmakuMatchMethodUis.map { it.method }
    val enabled = current.filter { it in known }
    val disabled = danmakuMatchMethodUis.filter { it.method !in enabled }
    Column(modifier = modifier.padding(horizontal = 16.dp).focusGroup()) {
        enabled.forEachIndexed { index, method ->
            val ui = danmakuMatchMethodUis.first { it.method == method }
            val canMoveUp = index > 0
            val canMoveDown = index < enabled.lastIndex
            Row(
                modifier = Modifier.fillMaxWidth().focusGroup().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(ui.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        ui.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // TV 端首尾保持 enabled = true 仅视觉弱化，避免排序到达顶/底端时焦点瞬间丢失
                IconButton(
                    enabled = isTv || canMoveUp,
                    onClick = {
                        if (!canMoveUp) return@IconButton
                        val reordered = enabled.toMutableList()
                        reordered[index] = reordered[index - 1]
                        reordered[index - 1] = method
                        onChange(reordered)
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Icon(
                        Icons.Filled.KeyboardArrowUp,
                        contentDescription = "上移",
                        tint = if (canMoveUp) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)
                        },
                    )
                }
                IconButton(
                    enabled = isTv || canMoveDown,
                    onClick = {
                        if (!canMoveDown) return@IconButton
                        val reordered = enabled.toMutableList()
                        reordered[index] = reordered[index + 1]
                        reordered[index + 1] = method
                        onChange(reordered)
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Icon(
                        Icons.Filled.KeyboardArrowDown,
                        contentDescription = "下移",
                        tint = if (canMoveDown) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)
                        },
                    )
                }
                Switch(
                    checked = true,
                    onCheckedChange = { on -> if (!on) onChange(enabled - method) },
                    modifier = Modifier.tvFocusHighlight(),
                )
            }
        }
        if (disabled.isNotEmpty()) {
            Text(
                "已禁用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
            )
            disabled.forEach { ui ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .tvFocusHighlight()
                        .toggleable(
                            value = false,
                            role = Role.Switch,
                            onValueChange = { on -> if (on) onChange(enabled + ui.method) },
                        )
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(ui.title, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            ui.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = false,
                        onCheckedChange = null,
                    )
                }
            }
        }
    }
}
