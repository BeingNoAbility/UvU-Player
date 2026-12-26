package io.github.beingnoability.uvuplayer.ui.recent

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import io.github.beingnoability.uvuplayer.ui.components.EpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.UvUProtocolIconBadge
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.components.formatEpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.formatRemainingTime
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs

@Composable
internal fun rememberPlaybackThumbnail(
    thumbnailStore: PlaybackThumbnailStore,
    mediaKey: String,
    thumbVersion: Long,
): ImageBitmap? {
    var bitmap by remember(mediaKey) { mutableStateOf(thumbnailStore.peekCached(mediaKey)) }
    LaunchedEffect(thumbnailStore, mediaKey, thumbVersion) {
        bitmap = thumbnailStore.loadImageBitmap(mediaKey)
    }
    return bitmap
}

@Composable
internal fun PhoneHeroContinueCard(
    record: PlaybackRecord,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    onContinue: () -> Unit,
    onPlayFromStart: () -> Unit,
    onRemove: () -> Unit,
    onOpenFolder: (() -> Unit)? = null,
    onPlayNextEpisode: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val displayTitle = remember(record.title) { cleanMediaDisplayTitle(record.title) }
    val episodeBadge = remember(record.title) { formatEpisodeBadge(record.title) }
    val remainingText = formatRemainingTime(context, record.position_ms, record.duration_ms)
    val thumbnail = rememberPlaybackThumbnail(thumbnailStore, record.media_key, thumbVersion)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = UvUShapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .clip(UvUShapes.large)
            .clickable(onClick = onContinue),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            PhoneHeroThumbnailFrame(
                record = record,
                episodeBadge = episodeBadge,
                thumbnail = thumbnail,
            )
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                val metaLine = buildString {
                    if (remainingText.isNotEmpty()) append(remainingText)
                    if (record.duration_ms > 0L) {
                        if (isNotEmpty()) append(" · ")
                        append("${formatTimeMs(record.position_ms)} / ${formatTimeMs(record.duration_ms)}")
                    }
                    if (isEmpty()) append(FileFormatUtil.formatDate(record.last_played_at))
                }
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = onContinue) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_recent_action_resume))
                    }
                    RecentRecordOverflowMenu(
                        includeContinueItem = false,
                        onContinue = onContinue,
                        onPlayFromStart = onPlayFromStart,
                        onRemove = onRemove,
                        onOpenFolder = onOpenFolder,
                        onPlayNextEpisode = onPlayNextEpisode,
                    )
                }
            }
        }
    }
}

@Composable
private fun PhoneHeroThumbnailFrame(
    record: PlaybackRecord,
    episodeBadge: String?,
    thumbnail: ImageBitmap?,
) {
    // 16:9 暗色影院视口框 + 进度帧全出血封面 + 上下渐变遮罩 + 底部微进度条
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF1A2233), Color(0xFF10131A)),
                ),
            ),
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Black.copy(alpha = 0.52f),
                            0.32f to Color.Transparent,
                            0.68f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.64f),
                        ),
                    ),
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SourceTagBadge(record.source_kind)
            if (episodeBadge != null) EpisodeBadge(episodeBadge)
        }
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(56.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(
                    if (thumbnail != null) Color.Black.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(34.dp),
            )
        }
        if (record.duration_ms > 0L) {
            LinearProgressIndicator(
                progress = { record.watch_progress.toFloat().coerceIn(0f, 1f) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp),
                trackColor = Color.White.copy(alpha = 0.2f),
            )
        }
    }
}

@Composable
internal fun PhoneRecentCard(
    record: PlaybackRecord,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    onContinue: () -> Unit,
    onPlayFromStart: () -> Unit,
    onRemove: () -> Unit,
    onOpenFolder: (() -> Unit)? = null,
    onPlayNextEpisode: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val displayTitle = remember(record.title) { cleanMediaDisplayTitle(record.title) }
    val episodeBadge = remember(record.title) { formatEpisodeBadge(record.title) }
    val remainingText = formatRemainingTime(context, record.position_ms, record.duration_ms)
    val thumbnail = rememberPlaybackThumbnail(thumbnailStore, record.media_key, thumbVersion)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clip(UvUShapes.medium)
            .clickable(onClick = onContinue),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .height(54.dp)
                    .clip(UvUShapes.small)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xFF1D2434), Color(0xFF12151D)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbnail != null) {
                    Image(
                        bitmap = thumbnail,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0.5f to Color.Transparent,
                                    1.0f to Color.Black.copy(alpha = 0.55f),
                                ),
                            ),
                    )
                } else {
                    UvUProtocolIconBadge(providerId = record.source_kind, size = 34.dp)
                }
                if (record.duration_ms > 0L) {
                    LinearProgressIndicator(
                        progress = { record.watch_progress.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(3.dp),
                        trackColor = Color.White.copy(alpha = 0.22f),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SourceTagBadge(record.source_kind)
                    if (episodeBadge != null) EpisodeBadge(episodeBadge)
                    val detail = remainingText.ifEmpty { FileFormatUtil.formatDate(record.last_played_at) }
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            RecentRecordOverflowMenu(
                includeContinueItem = true,
                onContinue = onContinue,
                onPlayFromStart = onPlayFromStart,
                onRemove = onRemove,
                onOpenFolder = onOpenFolder,
                onPlayNextEpisode = onPlayNextEpisode,
            )
        }
    }
}

@Composable
private fun RecentRecordOverflowMenu(
    includeContinueItem: Boolean,
    onContinue: () -> Unit,
    onPlayFromStart: () -> Unit,
    onRemove: () -> Unit,
    onOpenFolder: (() -> Unit)? = null,
    onPlayNextEpisode: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menuExpanded = true }) {
            Icon(
                Icons.Rounded.MoreVert,
                contentDescription = stringResource(R.string.ui_action_more_options_cd),
            )
        }
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            if (includeContinueItem) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_recent_action_resume)) },
                    leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onContinue()
                    },
                )
            }
            if (onPlayNextEpisode != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_recent_action_play_next)) },
                    leadingIcon = { Icon(Icons.Rounded.SkipNext, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onPlayNextEpisode()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ui_recent_action_restart)) },
                leadingIcon = { Icon(Icons.Rounded.Replay, contentDescription = null) },
                onClick = {
                    menuExpanded = false
                    onPlayFromStart()
                },
            )
            if (onOpenFolder != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_recent_action_open_folder)) },
                    leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onOpenFolder()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ui_recent_action_remove)) },
                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                onClick = {
                    menuExpanded = false
                    onRemove()
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvContinueWatchingCard(
    record: PlaybackRecord,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    onPlay: () -> Unit,
    onOpenMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val displayTitle = remember(record.title) { cleanMediaDisplayTitle(record.title) }
    val episodeBadge = remember(record.title) { formatEpisodeBadge(record.title) }
    val remainingText = formatRemainingTime(context, record.position_ms, record.duration_ms)
    val thumbnail = rememberPlaybackThumbnail(thumbnailStore, record.media_key, thumbVersion)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight(shape = UvUShapes.medium, scaleOnFocus = 1.04f)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    event.nativeKeyEvent.repeatCount == 0 &&
                    event.key == Key.Menu
                ) {
                    onOpenMenu()
                    true
                } else {
                    false
                }
            }
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onPlay,
                onLongClick = onOpenMenu,
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xFF1D2434), Color(0xFF12151D)),
                        ),
                    ),
            ) {
                if (thumbnail != null) {
                    Image(
                        bitmap = thumbnail,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0.0f to Color.Black.copy(alpha = 0.52f),
                                    0.35f to Color.Transparent,
                                    0.65f to Color.Transparent,
                                    1.0f to Color.Black.copy(alpha = 0.65f),
                                ),
                            ),
                    )
                }
                Row(
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SourceTagBadge(record.source_kind)
                    if (episodeBadge != null) EpisodeBadge(episodeBadge)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(44.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (thumbnail != null) Color.Black.copy(alpha = 0.42f) else Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = if (thumbnail != null) 0.94f else 0.78f),
                        modifier = Modifier.size(30.dp),
                    )
                }
                if (record.duration_ms > 0L) {
                    LinearProgressIndicator(
                        progress = { record.watch_progress.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(4.dp),
                        trackColor = Color.White.copy(alpha = 0.2f),
                    )
                }
            }
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    minLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = remainingText.ifEmpty { FileFormatUtil.formatDate(record.last_played_at) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun TvRecentRecordActionDialog(
    target: PlaybackRecord,
    onDismiss: () -> Unit,
    onResume: () -> Unit,
    onRestart: () -> Unit,
    onRemove: () -> Unit,
    onOpenFolder: (() -> Unit)? = null,
    onPlayNextEpisode: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = cleanMediaDisplayTitle(target.title),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TvRecordActionItem(
                    icon = Icons.Rounded.PlayArrow,
                    label = stringResource(R.string.ui_recent_action_resume),
                    onClick = onResume,
                )
                if (onPlayNextEpisode != null) {
                    TvRecordActionItem(
                        icon = Icons.Rounded.SkipNext,
                        label = stringResource(R.string.ui_recent_action_play_next),
                        onClick = onPlayNextEpisode,
                    )
                }
                TvRecordActionItem(
                    icon = Icons.Rounded.Replay,
                    label = stringResource(R.string.ui_recent_action_restart),
                    onClick = onRestart,
                )
                if (onOpenFolder != null) {
                    TvRecordActionItem(
                        icon = Icons.Rounded.FolderOpen,
                        label = stringResource(R.string.ui_recent_action_open_folder),
                        onClick = onOpenFolder,
                    )
                }
                TvRecordActionItem(
                    icon = Icons.Rounded.DeleteOutline,
                    label = stringResource(R.string.ui_recent_action_remove_this),
                    isDestructive = true,
                    onClick = onRemove,
                )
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
internal fun TvRecordActionItem(
    icon: ImageVector,
    label: String,
    isDestructive: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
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
        Icon(imageVector = icon, contentDescription = null, tint = tint)
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}

@Composable
internal fun SourceTagBadge(providerId: String) {
    val context = LocalContext.current
    val presentation = resolveSourceBadgePresentation(context, providerId)
    Surface(
        color = if (presentation.providerMissing) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        contentColor = if (presentation.providerMissing) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSecondaryContainer
        },
        shape = RoundedCornerShape(4.dp),
    ) {
        Text(
            presentation.label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
