package io.github.beingnoability.uvuplayer.ui.recent

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.components.EpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.UvUEmptyPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUProtocolIconBadge
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.components.formatEpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.formatRemainingTime
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SourceBadgePresentation(
    val label: String,
    val providerMissing: Boolean,
)

internal fun resolveSourceBadgePresentation(
    context: Context,
    providerId: String,
    findProvider: (String) -> MediaSourceProvider? = MediaSourceRegistry::find,
): SourceBadgePresentation {
    val provider = findProvider(providerId)
    return if (provider != null) {
        SourceBadgePresentation(label = provider.resolveDisplayName(context), providerMissing = false)
    } else {
        SourceBadgePresentation(
            label = context.localizedStringOrFallback(
                R.string.ui_recent_plugin_not_installed,
                "Plugin not installed ($providerId)",
                providerId,
            ),
            providerMissing = true,
        )
    }
}

// Pure-JVM overload retained for existing unit tests; UI always calls resolveSourceBadgePresentation(context, ...).
internal fun resolveSourceBadgePresentation(
    providerId: String,
    findProvider: (String) -> MediaSourceProvider? = MediaSourceRegistry::find,
): SourceBadgePresentation {
    val provider = findProvider(providerId)
    return if (provider != null) {
        SourceBadgePresentation(label = provider.displayName, providerMissing = false)
    } else {
        SourceBadgePresentation(label = "插件未安装 ($providerId)", providerMissing = true)
    }
}

internal sealed interface RecentRecordLaunchResult {
    data class Ready(val media: PlayableMedia) : RecentRecordLaunchResult
    data class Unavailable(val message: String) : RecentRecordLaunchResult
}

internal suspend fun prepareRecentRecordLaunch(
    context: Context,
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
): RecentRecordLaunchResult = prepareRecentRecordLaunchInternal(
    record = record,
    registry = registry,
    context = context,
) { provider, req ->
    provider.validateRecentLaunch(context, req)
}

internal suspend fun prepareRecentRecordLaunch(
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
    prepareWithProvider: suspend (MediaSourceProvider, PlaybackPrepareRequest) -> io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget,
): RecentRecordLaunchResult = prepareRecentRecordLaunchInternal(
    record = record,
    registry = registry,
    context = null,
    prepareWithProvider = prepareWithProvider,
)

private suspend fun prepareRecentRecordLaunchInternal(
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
    context: Context? = null,
    prepareWithProvider: suspend (MediaSourceProvider, PlaybackPrepareRequest) -> io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget,
): RecentRecordLaunchResult {
    val provider = if (registry != null) {
        registry.find(record.source_kind)
    } else {
        MediaSourceRegistry.find(record.source_kind)
    } ?: return RecentRecordLaunchResult.Unavailable(
        context?.localizedStringOrFallback(
            R.string.ui_recent_plugin_missing_error,
            "Source plugin not installed (${record.source_kind}); cannot play this history item",
            record.source_kind,
        ) ?: "来源插件未安装（${record.source_kind}），无法播放此历史记录",
    )

    val prepared = runSuspendCatching {
        withContext(Dispatchers.IO) {
            prepareWithProvider(
                provider,
                PlaybackPrepareRequest(
                    url = record.url.ifBlank { record.content_uri.orEmpty() },
                    providerId = record.source_kind,
                    contentUri = record.content_uri,
                    mediaKey = record.media_key,
                    title = record.title,
                ),
            )
        }
    }.getOrElse { err ->
        val providerName = context?.let { provider.resolveDisplayName(it) } ?: provider.displayName
        return RecentRecordLaunchResult.Unavailable(
            err.message ?: (
                context?.localizedStringOrFallback(
                    R.string.ui_recent_prepare_failed,
                    "Failed to prepare $providerName playback",
                    providerName,
                ) ?: "Failed to prepare $providerName playback"
                ),
        )
    }

    return RecentRecordLaunchResult.Ready(
        PlayableMedia(
            // 始终把规范 recordUrl 交给 PlayerActivity，由 EpisodeLoader 唯一一次做 302 展开，彻底杜绝 OpenList 二次探测 401
            url = prepared.recordUrl.ifBlank { prepared.url },
            headers = prepared.headers,
            title = record.title,
            sourceKind = prepared.sourceKind,
            providerId = prepared.providerId,
            contentUri = prepared.contentUri,
            mediaKey = prepared.mediaKey ?: record.media_key,
            fileSizeBytes = prepared.fileSizeBytes,
        ),
    )
}

/** 选择 Phone Hero 卡展示记录：优先首条未看完记录，全部已看完则取最新一条。 */
internal fun selectHeroContinueRecord(records: List<PlaybackRecord>): PlaybackRecord? {
    if (records.isEmpty()) return null
    return records.firstOrNull { it.is_completed == 0L && it.watch_progress < 0.95 } ?: records.first()
}

/**
 * 家电级「继续观看」页：
 * - 状态托管在 `HomeRoute` 级 [RecentPlayViewModel]，切换 Tab 零闪白转圈；
 * - Phone：首条未看完记录升格为 Continue Watching Hero 卡，其余为圆角卡片 + Snackbar 延迟撤销删除；
 * - Android TV：3 列 16:9 媒体大卡片网格，支持长按 / `Key.Menu` 呼出操作菜单（继续播放 / 从头播放 / 移除）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentPlayScreen(
    onPlay: (PlayableMedia) -> Unit,
    playbackRepo: PlaybackRecordRepository,
    recentPlayViewModel: RecentPlayViewModel? = null,
    onNavigateToMediaSource: (() -> Unit)? = null,
) {
    val uiContext = LocalContext.current
    val context = uiContext.applicationContext
    val thumbnailStore = remember(context) { PlaybackThumbnailStoreProvider.get(context) }
    val thumbVersion by thumbnailStore.version.collectAsStateWithLifecycle()
    val viewModel = recentPlayViewModel ?: viewModel(
        factory = remember(playbackRepo, thumbnailStore) {
            RecentPlayViewModelFactory(playbackRepo = playbackRepo, thumbnailStore = thumbnailStore)
        },
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val resolvedErrorMessage = uiState.errorMessage
        ?: uiState.errorMessageRes?.let { stringResource(it) }
    val allVisibleRecords = uiState.visibleRecords
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val showSearchEntry = allVisibleRecords.size >= RECENT_SEARCH_THRESHOLD || searchActive
    val visibleRecords = remember(allVisibleRecords, searchActive, searchQuery) {
        val kw = if (searchActive) searchQuery.trim() else ""
        if (kw.isEmpty()) {
            allVisibleRecords
        } else {
            allVisibleRecords.filter { rec ->
                rec.title.contains(kw, ignoreCase = true) ||
                    cleanMediaDisplayTitle(rec.title).contains(kw, ignoreCase = true)
            }
        }
    }
    val changeVersion by playbackRepo.changeVersion.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val windowWidthDp = rememberWindowContainerWidthDp()
    val nonTvGridColumns = when {
        isTv -> 3
        windowWidthDp >= 840.dp -> 3
        windowWidthDp >= 600.dp -> 2
        else -> 1
    }
    val snackbarHostState = remember { SnackbarHostState() }

    var showClearConfirm by remember { mutableStateOf(false) }
    var tvActionRecord by remember { mutableStateOf<PlaybackRecord?>(null) }
    var tvActionRecordIndex by remember { mutableIntStateOf(-1) }
    var pendingRefocusIndex by remember { mutableIntStateOf(-1) }
    var pendingFocusEmptyAction by remember { mutableStateOf(false) }
    var initialAutoFocused by rememberSaveable { mutableStateOf(false) }
    val emptyActionFocusRequester = remember { FocusRequester() }
    val searchInputFocusRequester = remember { FocusRequester() }
    val cardFocusRequesters = remember(visibleRecords.map { it.media_key }) {
        List(visibleRecords.size) { FocusRequester() }
    }

    LaunchedEffect(isTv, searchActive) {
        if (isTv && searchActive) {
            withFrameNanos { }
            runCatching { searchInputFocusRequester.requestFocus() }
        }
    }

    AppBackHandler(enabled = searchActive) {
        searchActive = false
        searchQuery = ""
        if (isTv) {
            pendingRefocusIndex = 0
        }
    }

    LaunchedEffect(viewModel, changeVersion) {
        viewModel.refresh()
    }

    // 切 Tab 或离开页面时立即冲刷未落盘的撤销删除队列
    DisposableEffect(viewModel) {
        onDispose { viewModel.flushPendingDeletes() }
    }

    LaunchedEffect(isTv, visibleRecords.size, pendingFocusEmptyAction, pendingRefocusIndex) {
        if (!isTv) return@LaunchedEffect
        if (visibleRecords.isEmpty()) {
            // 仅在删光最后一条或清空全部后落焦「前往媒体源」，首次空态进入不抢左侧 NavigationRail 首焦
            if (pendingFocusEmptyAction && onNavigateToMediaSource != null) {
                pendingFocusEmptyAction = false
                withFrameNanos { }
                runCatching { emptyActionFocusRequester.requestFocus() }
            }
            return@LaunchedEffect
        }
        pendingFocusEmptyAction = false
        if (pendingRefocusIndex >= 0) {
            val targetIdx = pendingRefocusIndex.coerceIn(0, visibleRecords.lastIndex)
            pendingRefocusIndex = -1
            withFrameNanos { }
            runCatching { cardFocusRequesters.getOrNull(targetIdx)?.requestFocus() }
        } else if (!initialAutoFocused) {
            initialAutoFocused = true
            withFrameNanos { }
            runCatching { cardFocusRequesters.firstOrNull()?.requestFocus() }
        }
    }

    suspend fun launchRecord(record: PlaybackRecord, fromStart: Boolean = false) {
        viewModel.flushPendingDeletes()
        viewModel.reportError(null)
        when (val result = prepareRecentRecordLaunch(uiContext, record)) {
            is RecentRecordLaunchResult.Ready -> {
                if (fromStart) {
                    viewModel.resetProgressForRestart(record)
                }
                onPlay(result.media)
            }
            is RecentRecordLaunchResult.Unavailable -> viewModel.reportError(result.message)
        }
    }

    fun requestPhoneUndoableDelete(record: PlaybackRecord) {
        viewModel.scheduleUndoableDelete(record.media_key)
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val cleanTitle = cleanMediaDisplayTitle(record.title)
            val result = snackbarHostState.showSnackbar(
                message = uiContext.localizedStringOrFallback(
                    R.string.ui_recent_removed_snackbar,
                    "Removed \"$cleanTitle\"",
                    cleanTitle,
                ),
                actionLabel = uiContext.localizedStringOrFallback(R.string.ui_action_undo, "Undo"),
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                viewModel.undoDelete(record.media_key)
            } else {
                // 仅提交当前 Snackbar 对应的 media_key，避免连续删除第 2 条时旧 Snackbar 被替换而误删第 2 条
                viewModel.commitPendingDelete(record.media_key)
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = if (isTv) Color.Transparent else MaterialTheme.colorScheme.background,
        topBar = {
            if (!isTv) {
                TopAppBar(
                    title = { Text(stringResource(R.string.ui_tab_recent)) },
                    windowInsets = TopAppBarDefaults.windowInsets,
                    actions = {
                        if (showSearchEntry) {
                            IconButton(
                                onClick = {
                                    if (searchActive) {
                                        searchActive = false
                                        searchQuery = ""
                                    } else {
                                        searchActive = true
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = if (searchActive) Icons.Rounded.Close else Icons.Rounded.Search,
                                    contentDescription = stringResource(
                                        if (searchActive) R.string.ui_recent_close_search_cd else R.string.ui_recent_search_cd,
                                    ),
                                )
                            }
                        }
                        if (allVisibleRecords.isNotEmpty()) {
                            TextButton(onClick = { showClearConfirm = true }) {
                                Text(stringResource(R.string.ui_action_clear))
                            }
                        }
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (isTv) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = stringResource(R.string.ui_tab_recent), style = MaterialTheme.typography.headlineMedium)
                    if (allVisibleRecords.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.ui_tv_long_press_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (showSearchEntry) {
                                TextButton(
                                    onClick = {
                                        if (searchActive) {
                                            searchActive = false
                                            searchQuery = ""
                                        } else {
                                            searchActive = true
                                        }
                                    },
                                    modifier = Modifier.tvFocusHighlight(),
                                ) {
                                    Icon(
                                        imageVector = if (searchActive) Icons.Rounded.Close else Icons.Rounded.Search,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        stringResource(
                                            if (searchActive) R.string.ui_recent_collapse_search else R.string.ui_action_search,
                                        ),
                                    )
                                }
                            }
                            TextButton(
                                onClick = { showClearConfirm = true },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.ui_action_clear_all))
                            }
                        }
                    }
                }
            }

            if (searchActive) {
                if (isTv) {
                    TvFriendlyOutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.ui_recent_search_placeholder)) },
                        singleLine = true,
                        downFocusRequester = cardFocusRequesters.firstOrNull(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                            .focusRequester(searchInputFocusRequester),
                    )
                } else {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.ui_recent_search_placeholder)) },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = stringResource(R.string.ui_recent_clear_query_cd),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            }

            resolvedErrorMessage?.let { err ->
                if (visibleRecords.isNotEmpty()) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp, vertical = 6.dp),
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when {
                    uiState.loading && visibleRecords.isEmpty() -> UvULoadingPlaceholder()
                    visibleRecords.isEmpty() -> UvUEmptyPlaceholder(
                        title = when {
                            searchActive && searchQuery.isNotBlank() -> stringResource(R.string.ui_recent_search_empty_title)
                            else -> resolvedErrorMessage ?: stringResource(R.string.ui_recent_empty_title)
                        },
                        subtitle = if (searchActive && searchQuery.isNotBlank()) {
                            stringResource(R.string.ui_recent_search_empty_subtitle)
                        } else {
                            stringResource(R.string.ui_recent_empty_subtitle)
                        },
                        isErrorTitle = resolvedErrorMessage != null && !searchActive,
                        actionLabel = when {
                            searchActive && searchQuery.isNotBlank() -> stringResource(R.string.ui_recent_clear_filter)
                            onNavigateToMediaSource != null -> stringResource(R.string.ui_recent_go_to_sources)
                            else -> null
                        },
                        actionButtonModifier = Modifier.focusRequester(emptyActionFocusRequester),
                        onAction = if (searchActive && searchQuery.isNotBlank()) {
                            { searchQuery = "" }
                        } else {
                            onNavigateToMediaSource
                        },
                    )
                    isTv -> {
                        // TV 10-Foot 3 列 16:9 媒体大卡片网格（10dp 缓冲边距防 1.04f 缩放裁切）
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier.fillMaxSize().focusGroup(),
                            contentPadding = PaddingValues(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            itemsIndexed(visibleRecords, key = { _, it -> it.media_key }) { index, record ->
                                TvContinueWatchingCard(
                                    record = record,
                                    thumbnailStore = thumbnailStore,
                                    thumbVersion = thumbVersion,
                                    onPlay = { scope.launch { launchRecord(record) } },
                                    onOpenMenu = {
                                        tvActionRecord = record
                                        tvActionRecordIndex = index
                                    },
                                    modifier = cardFocusRequesters.getOrNull(index)
                                        ?.let { Modifier.focusRequester(it) } ?: Modifier,
                                )
                            }
                        }
                    }
                    nonTvGridColumns > 1 -> {
                        val heroRecord = remember(visibleRecords) { selectHeroContinueRecord(visibleRecords) }
                        val restRecords = remember(visibleRecords, heroRecord) {
                            if (heroRecord == null) visibleRecords
                            else visibleRecords.filterNot { it.media_key == heroRecord.media_key }
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(nonTvGridColumns),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (heroRecord != null) {
                                item(
                                    key = "hero:${heroRecord.media_key}",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(modifier = Modifier.fillMaxWidth().widthIn(max = 680.dp)) {
                                            PhoneHeroContinueCard(
                                                record = heroRecord,
                                                thumbnailStore = thumbnailStore,
                                                thumbVersion = thumbVersion,
                                                onContinue = { scope.launch { launchRecord(heroRecord) } },
                                                onPlayFromStart = { scope.launch { launchRecord(heroRecord, fromStart = true) } },
                                                onRemove = { requestPhoneUndoableDelete(heroRecord) },
                                            )
                                        }
                                    }
                                }
                            }
                            if (restRecords.isNotEmpty()) {
                                item(
                                    key = "recent_list_header",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    Text(
                                        text = stringResource(R.string.ui_recent_more_records),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp, start = 4.dp),
                                    )
                                }
                                items(restRecords, key = { it.media_key }) { record ->
                                    PhoneRecentCard(
                                        record = record,
                                        thumbnailStore = thumbnailStore,
                                        thumbVersion = thumbVersion,
                                        onContinue = { scope.launch { launchRecord(record) } },
                                        onPlayFromStart = { scope.launch { launchRecord(record, fromStart = true) } },
                                        onRemove = { requestPhoneUndoableDelete(record) },
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        val heroRecord = remember(visibleRecords) { selectHeroContinueRecord(visibleRecords) }
                        val restRecords = remember(visibleRecords, heroRecord) {
                            if (heroRecord == null) visibleRecords
                            else visibleRecords.filterNot { it.media_key == heroRecord.media_key }
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (heroRecord != null) {
                                item(key = "hero:${heroRecord.media_key}") {
                                    PhoneHeroContinueCard(
                                        record = heroRecord,
                                        thumbnailStore = thumbnailStore,
                                        thumbVersion = thumbVersion,
                                        onContinue = { scope.launch { launchRecord(heroRecord) } },
                                        onPlayFromStart = { scope.launch { launchRecord(heroRecord, fromStart = true) } },
                                        onRemove = { requestPhoneUndoableDelete(heroRecord) },
                                    )
                                }
                            }
                            if (restRecords.isNotEmpty()) {
                                item(key = "recent_list_header") {
                                    Text(
                                        text = stringResource(R.string.ui_recent_more_records),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp, start = 4.dp),
                                    )
                                }
                                items(restRecords, key = { it.media_key }) { record ->
                                    PhoneRecentCard(
                                        record = record,
                                        thumbnailStore = thumbnailStore,
                                        thumbVersion = thumbVersion,
                                        onContinue = { scope.launch { launchRecord(record) } },
                                        onPlayFromStart = { scope.launch { launchRecord(record, fromStart = true) } },
                                        onRemove = { requestPhoneUndoableDelete(record) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    tvActionRecord?.let { target ->
        AlertDialog(
            onDismissRequest = { tvActionRecord = null },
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
                        onClick = {
                            tvActionRecord = null
                            scope.launch { launchRecord(target, fromStart = false) }
                        },
                    )
                    TvRecordActionItem(
                        icon = Icons.Rounded.Replay,
                        label = stringResource(R.string.ui_recent_action_restart),
                        onClick = {
                            tvActionRecord = null
                            scope.launch { launchRecord(target, fromStart = true) }
                        },
                    )
                    TvRecordActionItem(
                        icon = Icons.Rounded.DeleteOutline,
                        label = stringResource(R.string.ui_recent_action_remove_this),
                        isDestructive = true,
                        onClick = {
                            val idx = tvActionRecordIndex
                            tvActionRecord = null
                            if (visibleRecords.size <= 1) {
                                pendingFocusEmptyAction = true
                            } else {
                                pendingRefocusIndex = idx
                            }
                            viewModel.deleteImmediately(target.media_key)
                        },
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tvActionRecord = null }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_close))
                }
            },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.ui_recent_clear_dialog_title)) },
            text = { Text(stringResource(R.string.ui_recent_clear_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        pendingFocusEmptyAction = true
                        viewModel.clearAll()
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_clear)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirm = false },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }
}

@Composable
private fun rememberPlaybackThumbnail(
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
private fun PhoneHeroContinueCard(
    record: PlaybackRecord,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    onContinue: () -> Unit,
    onPlayFromStart: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val displayTitle = remember(record.title) { cleanMediaDisplayTitle(record.title) }
    val episodeBadge = remember(record.title) { formatEpisodeBadge(record.title) }
    val remainingText = formatRemainingTime(context, record.position_ms, record.duration_ms)
    val thumbnail = rememberPlaybackThumbnail(thumbnailStore, record.media_key, thumbVersion)
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = UvUShapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .clip(UvUShapes.large)
            .clickable(onClick = onContinue),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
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
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ui_recent_action_restart)) },
                                leadingIcon = { Icon(Icons.Rounded.Replay, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onPlayFromStart()
                                },
                            )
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
            }
        }
    }
}

@Composable
private fun PhoneRecentCard(
    record: PlaybackRecord,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    onContinue: () -> Unit,
    onPlayFromStart: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val displayTitle = remember(record.title) { cleanMediaDisplayTitle(record.title) }
    val episodeBadge = remember(record.title) { formatEpisodeBadge(record.title) }
    val remainingText = formatRemainingTime(context, record.position_ms, record.duration_ms)
    val thumbnail = rememberPlaybackThumbnail(thumbnailStore, record.media_key, thumbVersion)
    var menuExpanded by remember { mutableStateOf(false) }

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
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ui_recent_action_resume)) },
                        leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onContinue()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ui_recent_action_restart)) },
                        leadingIcon = { Icon(Icons.Rounded.Replay, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onPlayFromStart()
                        },
                    )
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
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvContinueWatchingCard(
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
                if (event.type == KeyEventType.KeyDown && event.key == Key.Menu) {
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
private fun TvRecordActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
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

private const val RECENT_SEARCH_THRESHOLD = 15

@Composable
private fun SourceTagBadge(providerId: String) {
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
