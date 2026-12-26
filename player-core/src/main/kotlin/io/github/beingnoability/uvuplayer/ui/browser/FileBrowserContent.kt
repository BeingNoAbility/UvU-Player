package io.github.beingnoability.uvuplayer.ui.browser

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.ui.components.EpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.UvUMediaEntryRow
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.components.formatEpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.isMediaWatched
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import kotlinx.coroutines.delay

@Composable
internal fun EntryRow(
    entry: MediaEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    playbackRecord: PlaybackRecord? = null,
    onOpenFileMenu: (() -> Unit)? = null,
) {
    if (entry.isDirectory || onOpenFileMenu == null) {
        UvUMediaEntryRow(
            entry = entry,
            onClick = onClick,
            modifier = modifier,
            playbackRecord = playbackRecord,
        )
    } else {
        BrowserVideoEntryRow(
            entry = entry,
            playbackRecord = playbackRecord,
            onClick = onClick,
            onOpenFileMenu = onOpenFileMenu,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BrowserVideoEntryRow(
    entry: MediaEntry,
    playbackRecord: PlaybackRecord?,
    onClick: () -> Unit,
    onOpenFileMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayTitle = remember(entry.name) { cleanMediaDisplayTitle(entry.name) }
    val badge = remember(entry.name) { formatEpisodeBadge(entry.name) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type == KeyEventType.KeyDown &&
                    keyEvent.nativeKeyEvent.repeatCount == 0 &&
                    keyEvent.key == Key.Menu
                ) {
                    onOpenFileMenu()
                    true
                } else {
                    false
                }
            }
            .tvFocusHighlight(shape = UvUShapes.medium)
            .clip(UvUShapes.medium)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onOpenFileMenu,
            ),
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
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
                if (playbackRecord != null && (progress > 0.0 || playbackRecord.is_completed == 1L)) {
                    Spacer(Modifier.height(6.dp))
                    val effectiveProgress = if (playbackRecord.is_completed == 1L) 1.0 else progress
                    val pct = (effectiveProgress * 100).toInt().coerceIn(0, 100)
                    val isWatched = playbackRecord.is_completed == 1L ||
                        (playbackRecord.duration_ms > 0L && isMediaWatched(playbackRecord.position_ms, playbackRecord.duration_ms))
                    val statusLabel = when {
                        isWatched -> stringResource(R.string.ui_remaining_watched)
                        playbackRecord.duration_ms > 0L ->
                            "${formatTimeMs(playbackRecord.position_ms)} / ${formatTimeMs(playbackRecord.duration_ms)} · $pct%"
                        else -> stringResource(R.string.ui_entry_watched_percent, pct)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LinearProgressIndicator(
                            progress = { effectiveProgress.toFloat().coerceIn(0f, 1f) },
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

/**
 * 封面大格模式下的 2:3 目录卡片：
 * - 优先同步命中内存缓存零闪烁；未命中时严格按 200ms 视口防抖后异步探测 `folder.jpg`/`poster.jpg`，滑出即取消；
 * - 无封面时渲染精致渐变底色 + 目录图标占位卡，底部保留 2 行防裁切标题。
 */
@Composable
internal fun FolderCoverCard(
    entry: MediaEntry,
    coverKey: String,
    source: MediaSource,
    coverRepository: FolderCoverRepository,
    refreshVersion: Int,
    resumeVersion: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(coverKey, refreshVersion) {
        mutableStateOf<Bitmap?>(coverRepository.getMemoryCached(coverKey))
    }
    LaunchedEffect(coverKey, source, refreshVersion, resumeVersion) {
        if (bitmap != null) return@LaunchedEffect
        val cached = coverRepository.getMemoryCached(coverKey)
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }
        // 200ms 滚动防抖：快速滑动期间被 Compose 滑出释放时自动取消，零多余网络请求
        delay(200L)
        bitmap = coverRepository.loadFolderCover(
            cacheKey = coverKey,
            source = source,
            folderPath = entry.path,
        )
    }

    val surfaceTop = MaterialTheme.colorScheme.surfaceContainerHigh
    val surfaceBottom = MaterialTheme.colorScheme.surfaceContainerLow
    val placeholderBrush = remember(surfaceTop, surfaceBottom) {
        Brush.verticalGradient(listOf(surfaceTop, surfaceBottom))
    }

    Surface(
        shape = UvUShapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight(shape = UvUShapes.medium)
            .clip(UvUShapes.medium)
            .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .background(placeholderBrush),
                contentAlignment = Alignment.Center,
            ) {
                val loadedBitmap = bitmap
                if (loadedBitmap != null && !loadedBitmap.isRecycled) {
                    val imageBitmap = remember(loadedBitmap) { loadedBitmap.asImageBitmap() }
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = entry.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                        modifier = Modifier.size(44.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal fun browserIndexOrderFor(preset: WebDavSortPreset): BrowserIndexOrder = when (preset) {
    WebDavSortPreset.DEFAULT -> BrowserIndexOrder.DIRS_FIRST_NAME_ASC
    WebDavSortPreset.NAME_ASC -> BrowserIndexOrder.FLAT_NAME_ASC
    WebDavSortPreset.NAME_DESC -> BrowserIndexOrder.FLAT_NAME_DESC
    WebDavSortPreset.MODIFIED_DESC,
    WebDavSortPreset.MODIFIED_ASC,
    WebDavSortPreset.SIZE_DESC,
    WebDavSortPreset.SIZE_ASC,
    -> BrowserIndexOrder.NON_ALPHABETIC
}

@Composable
internal fun BrowserSortPresetPicker(
    selectedPreset: WebDavSortPreset,
    onSelect: (WebDavSortPreset) -> Unit,
    onDismiss: () -> Unit,
    isTv: Boolean = rememberIsTvDevice(),
) {
    val sortOptions = WebDavSortPreset.entries.map { preset ->
        UvUPickerOption(
            value = preset,
            label = stringResource(preset.displayNameRes),
            subtitle = stringResource(preset.descriptionRes),
        )
    }
    UvUOptionPickerSheetOrDialog(
        title = stringResource(R.string.ui_browser_sort_title),
        options = sortOptions,
        selectedValue = selectedPreset,
        onSelect = onSelect,
        onDismiss = onDismiss,
        isTv = isTv,
    )
}

@Composable
internal fun Breadcrumb(
    names: List<String>,
    onNavigate: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (names.size <= 1) {
        Text(
            text = names.firstOrNull().orEmpty(),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(names.size, names.lastOrNull()) {
        if (names.isNotEmpty()) {
            listState.animateScrollToItem(names.lastIndex)
        }
    }
    LazyRow(
        state = listState,
        modifier = modifier.focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(names, key = { index, name -> "$index:$name" }) { index, name ->
            if (index > 0) {
                Text(
                    " / ",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val isCurrent = index == names.lastIndex
            if (isCurrent) {
                // 末级当前目录不可点击/不可聚焦：消除 TV 按 DPAD_UP 进入顶栏后的无响应死焦点
                Text(
                    text = name,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            } else {
                Text(
                    text = name,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .tvFocusHighlight()
                        .clickable { onNavigate(index) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteSearchPanel(
    results: List<WebDavSearchResult>,
    isSearching: Boolean,
    searchedCount: Int,
    maxResultsReached: Boolean,
    error: String?,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onNavigate: (WebDavSearchResult) -> Unit,
    onPlay: (WebDavSearchResult) -> Unit,
    firstActionFocusRequester: FocusRequester? = null,
    decodeDisplayNames: Boolean = true,
) {
    val isTv = rememberIsTvDevice()
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val statusText = when {
                isSearching -> stringResource(R.string.ui_search_status_searching, searchedCount, results.size)
                results.isEmpty() -> stringResource(R.string.ui_search_status_empty)
                maxResultsReached -> stringResource(R.string.ui_search_status_found_limit, results.size)
                else -> stringResource(R.string.ui_search_status_found, results.size)
            }
            Text(
                text = if (isTv && results.isNotEmpty()) {
                    stringResource(R.string.ui_search_tv_open_folder_hint, statusText)
                } else {
                    statusText
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isSearching) {
                TextButton(
                    onClick = onStop,
                    modifier = Modifier
                        .then(
                            if (firstActionFocusRequester != null && results.isEmpty()) {
                                Modifier.focusRequester(firstActionFocusRequester)
                            } else {
                                Modifier
                            },
                        )
                        .tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_stop)) }
            }
        }
        if (isSearching) {
            CircularProgressIndicator(modifier = Modifier.padding(start = 16.dp, bottom = 8.dp))
        }
        if (error != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier
                        .then(
                            if (firstActionFocusRequester != null && !isSearching && results.isEmpty()) {
                                Modifier.focusRequester(firstActionFocusRequester)
                            } else {
                                Modifier
                            },
                        )
                        .tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_retry)) }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(results, key = { idx, it -> "${it.fullPath}:$idx" }) { index, result ->
                val displayName = remember(result.file.name, result.file.isDirectory, decodeDisplayNames) {
                    val baseName = if (decodeDisplayNames) {
                        decodeUrlComponentPreservingPlus(result.file.name)
                    } else {
                        result.file.name
                    }
                    if (result.file.isDirectory) baseName else cleanMediaDisplayTitle(baseName)
                }
                val displayRelativePath = remember(result.relativePath, decodeDisplayNames) {
                    if (decodeDisplayNames) decodeUrlComponentPreservingPlus(result.relativePath) else result.relativePath
                }
                val primaryAction: () -> Unit = {
                    if (result.file.isDirectory) onNavigate(result) else onPlay(result)
                }
                val firstItemModifier = if (index == 0 && firstActionFocusRequester != null) {
                    Modifier.focusRequester(firstActionFocusRequester)
                } else {
                    Modifier
                }

                if (isTv) {
                    // TV 端整卡点击直接播放/进目录，长按或 Menu 键跳转所在目录（零双按钮焦停负担）
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = UvUShapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(firstItemModifier)
                            .onPreviewKeyEvent { keyEvent ->
                                if (keyEvent.type == KeyEventType.KeyDown &&
                                    keyEvent.nativeKeyEvent.repeatCount == 0 &&
                                    keyEvent.key == Key.Menu
                                ) {
                                    onNavigate(result)
                                    true
                                } else {
                                    false
                                }
                            }
                            .tvFocusHighlight(shape = UvUShapes.medium)
                            .combinedClickable(
                                onClick = primaryAction,
                                onLongClick = { onNavigate(result) },
                            ),
                    ) {
                        SearchResultCardBody(
                            result = result,
                            displayName = displayName,
                            displayRelativePath = displayRelativePath,
                            trailingActions = null,
                        )
                    }
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = UvUShapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = primaryAction),
                    ) {
                        SearchResultCardBody(
                            result = result,
                            displayName = displayName,
                            displayRelativePath = displayRelativePath,
                            trailingActions = {
                                TextButton(onClick = { onNavigate(result) }) {
                                    Text(stringResource(R.string.ui_search_action_folder))
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchResultCardBody(
    result: WebDavSearchResult,
    displayName: String,
    displayRelativePath: String,
    trailingActions: (@Composable () -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (result.file.isDirectory) Icons.Filled.Folder else Icons.Filled.Movie,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Box(modifier = Modifier.heightIn(min = 36.dp).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Text(
                    displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val sxxExx = remember(result.file.name) { formatEpisodeBadge(result.file.name) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (sxxExx != null && !result.file.isDirectory) EpisodeBadge(sxxExx)
                Text(
                    displayRelativePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        trailingActions?.invoke()
    }
}
