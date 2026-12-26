package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import io.github.beingnoability.uvuplayer.playback.nextPlaybackWriteTimestamp
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BrowserFileMenuOptions(
    val showPlayFromStart: Boolean = true,
    val showMarkWatched: Boolean = false,
    val showMarkUnwatched: Boolean = false,
)

/**
 * 解析文件浏览快捷菜单可见项：
 * - 无痕模式（`!recordPlaybackHistory`）下严格仅保留「从头播放」，不暴露任何历史写操作；
 * - 正常模式下按当前进度动态显示「标记为已看」与「标记为未看」。
 */
internal fun resolveBrowserFileMenuActions(
    playbackRecord: PlaybackRecord?,
    recordPlaybackHistory: Boolean,
): BrowserFileMenuOptions {
    if (!recordPlaybackHistory) {
        return BrowserFileMenuOptions(
            showPlayFromStart = true,
            showMarkWatched = false,
            showMarkUnwatched = false,
        )
    }
    val alreadyWatched = playbackRecord != null &&
        (playbackRecord.is_completed == 1L || playbackRecord.watch_progress >= 0.95)
    return BrowserFileMenuOptions(
        showPlayFromStart = true,
        showMarkWatched = !alreadyWatched,
        showMarkUnwatched = playbackRecord != null,
    )
}

internal fun buildWatchedPlaybackRecord(
    mediaKey: String,
    entry: MediaEntry,
    resolvedMedia: PlayableMedia?,
    existingRecord: PlaybackRecord?,
    nowMs: Long = nextPlaybackWriteTimestamp(existingRecord?.last_played_at ?: 0L),
): PlaybackRecord {
    val dur = existingRecord?.duration_ms?.coerceAtLeast(0L) ?: 0L
    val sourceKind = resolvedMedia?.providerId
        ?: existingRecord?.source_kind
        ?: "LOCAL"
    val url = resolvedMedia?.url?.takeIf { it.isNotBlank() }
        ?: existingRecord?.url?.takeIf { it.isNotBlank() }
        ?: entry.path
    val contentUri = resolvedMedia?.contentUri ?: existingRecord?.content_uri
    val title = existingRecord?.title?.takeIf { it.isNotBlank() }
        ?: resolvedMedia?.title?.takeIf { it.isNotBlank() }
        ?: entry.name
    return PlaybackRecord(
        id = existingRecord?.id ?: 0L,
        media_key = mediaKey,
        source_kind = sourceKind,
        url = url,
        content_uri = contentUri,
        title = title,
        position_ms = dur,
        duration_ms = dur,
        watch_progress = 1.0,
        is_completed = 1L,
        last_played_at = nowMs,
    )
}

internal suspend fun markBrowserEntryWatched(
    entry: MediaEntry,
    mediaKey: String,
    source: MediaSource,
    existingRecord: PlaybackRecord?,
    playbackRepository: PlaybackRecordRepository?,
    recordPlaybackHistory: Boolean,
    progressWriter: PlaybackProgressWriter = PlaybackProgressWriter.default,
) {
    if (!recordPlaybackHistory || playbackRepository == null) return
    val resolvedMedia = runSuspendCatching {
        withContext(Dispatchers.IO) { source.resolvePlayMedia(entry) }
    }.getOrNull()
    val record = buildWatchedPlaybackRecord(
        mediaKey = mediaKey,
        entry = entry,
        resolvedMedia = resolvedMedia,
        existingRecord = existingRecord,
    )
    progressWriter.runBarrier {
        withContext(Dispatchers.IO) { playbackRepository.upsert(record) }
    }
}

internal suspend fun markBrowserEntryUnwatched(
    mediaKey: String,
    playbackRepository: PlaybackRecordRepository?,
    recordPlaybackHistory: Boolean,
    thumbnailStore: PlaybackThumbnailStore? = null,
    progressWriter: PlaybackProgressWriter = PlaybackProgressWriter.default,
    onNotifyHistoryRemoved: (String) -> Unit = PlayerExtensionHost::notifyMediaHistoryRemoved,
) {
    if (!recordPlaybackHistory || playbackRepository == null) return
    progressWriter.runBarrier {
        withContext(Dispatchers.IO) { playbackRepository.deleteByKey(mediaKey) }
    }
    thumbnailStore?.delete(mediaKey)
    onNotifyHistoryRemoved(mediaKey)
}

internal suspend fun resetBrowserEntryProgressForRestart(
    existingRecord: PlaybackRecord?,
    playbackRepository: PlaybackRecordRepository?,
    recordPlaybackHistory: Boolean,
    progressWriter: PlaybackProgressWriter = PlaybackProgressWriter.default,
) {
    if (!recordPlaybackHistory || playbackRepository == null || existingRecord == null) return
    val resetRecord = existingRecord.copy(
        position_ms = 0L,
        watch_progress = 0.0,
        is_completed = 0L,
        last_played_at = nextPlaybackWriteTimestamp(existingRecord.last_played_at),
    )
    progressWriter.runBarrier {
        withContext(Dispatchers.IO) { playbackRepository.upsert(resetRecord) }
    }
}

/**
 * 浏览器视频文件长按 / TV 遥控 Menu 快捷操作弹窗（严格只读媒体源，仅操作本地播放状态）。
 */
@Composable
internal fun BrowserFileActionDialog(
    entry: MediaEntry,
    playbackRecord: PlaybackRecord?,
    recordPlaybackHistory: Boolean,
    onPlayFromStart: () -> Unit,
    onMarkWatched: () -> Unit,
    onMarkUnwatched: () -> Unit,
    onDismiss: () -> Unit,
) {
    val options = resolveBrowserFileMenuActions(playbackRecord, recordPlaybackHistory)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = cleanMediaDisplayTitle(entry.name),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (options.showPlayFromStart) {
                    BrowserFileActionItem(
                        icon = Icons.Rounded.Replay,
                        label = stringResource(R.string.ui_browser_action_play_from_start),
                        onClick = onPlayFromStart,
                    )
                }
                if (options.showMarkWatched) {
                    BrowserFileActionItem(
                        icon = Icons.Rounded.CheckCircleOutline,
                        label = stringResource(R.string.ui_browser_action_mark_watched),
                        onClick = onMarkWatched,
                    )
                }
                if (options.showMarkUnwatched) {
                    BrowserFileActionItem(
                        icon = Icons.Rounded.RadioButtonUnchecked,
                        label = stringResource(R.string.ui_browser_action_mark_unwatched),
                        onClick = onMarkUnwatched,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_close))
            }
        },
    )
}

@Composable
private fun BrowserFileActionItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}
