package io.github.beingnoability.uvuplayer.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs

private val EPISODE_SXX_EXX_REGEX = Regex("(?i)(?:^|[^a-z0-9])S(\\d{1,2})\\s*E(\\d{1,3})(?:$|[^0-9])")

/** 从视频文件名中提取标准化 `SxxExx` 季集徽章文案；不匹配则返回 `null`。 */
fun formatEpisodeBadge(fileName: String): String? {
    val match = EPISODE_SXX_EXX_REGEX.find(fileName) ?: return null
    val season = match.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val episode = match.groupValues.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    return "S%02dE%02d".format(season, episode)
}

/** 跨模块统一季集徽章胶囊（如 `S01E02`）。 */
@Composable
fun EpisodeBadge(
    label: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

/** 跨模块统一媒体源卡片行（Phone 圆角卡片 + 40dp 协议徽标 + 行尾 MoreVert 菜单）。 */
@Composable
fun UvUMediaSourceRow(
    title: String,
    subtitle: String,
    isDirectory: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    providerId: String = "",
    enabled: Boolean = true,
    errorHint: String? = null,
    onEdit: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .clip(RoundedCornerShape(16.dp))
            .tvFocusHighlight(shape = RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UvUProtocolIconBadge(
                providerId = providerId,
                isDirectory = isDirectory,
                size = 40.dp,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!errorHint.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = errorHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (onEdit != null || onRemove != null) {
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        enabled = enabled,
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.ui_source_actions_cd))
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        if (onEdit != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ui_source_edit_connection)) },
                                leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onEdit()
                                },
                            )
                        }
                        if (onRemove != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ui_action_remove)) },
                                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onRemove()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 跨模块统一媒体目录/文件卡片条目（圆角卡片 + 清洗剧名 + 季集与进度胶囊）。 */
@Composable
fun UvUMediaEntryRow(
    entry: MediaEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    playbackRecord: PlaybackRecord? = null,
) {
    val displayTitle = remember(entry.name, entry.isDirectory) {
        if (entry.isDirectory) {
            decodeUrlComponentPreservingPlus(entry.name)
        } else {
            cleanMediaDisplayTitle(entry.name)
        }
    }
    val badge = remember(entry.name, entry.isDirectory) {
        if (entry.isDirectory) null else formatEpisodeBadge(entry.name)
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight(shape = UvUShapes.medium)
            .clip(UvUShapes.medium)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (entry.isDirectory) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (entry.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Movie,
                    contentDescription = null,
                    tint = if (entry.isDirectory) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (entry.isDirectory) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!entry.isDirectory) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (badge != null) EpisodeBadge(badge)
                        if (entry.size > 0L) {
                            Text(
                                text = FileFormatUtil.formatSize(entry.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (entry.lastModified > 0L) {
                            Text(
                                text = FileFormatUtil.formatDate(entry.lastModified),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val progress = playbackRecord?.watch_progress ?: 0.0
                    if (playbackRecord != null && progress > 0.0) {
                        Spacer(Modifier.height(6.dp))
                        val pct = (progress * 100).toInt().coerceIn(0, 100)
                        val statusLabel = if (playbackRecord.duration_ms > 0L) {
                            if (isMediaWatched(playbackRecord.position_ms, playbackRecord.duration_ms)) {
                                stringResource(R.string.ui_remaining_watched)
                            } else {
                                "${formatTimeMs(playbackRecord.position_ms)} / ${formatTimeMs(playbackRecord.duration_ms)} · $pct%"
                            }
                        } else {
                            stringResource(R.string.ui_entry_watched_percent, pct)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LinearProgressIndicator(
                                progress = { progress.toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp)),
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
