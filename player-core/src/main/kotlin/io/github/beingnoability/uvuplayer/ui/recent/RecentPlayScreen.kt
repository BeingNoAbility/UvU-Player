package io.github.beingnoability.uvuplayer.ui.recent

import android.content.Context
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.local.LocalDirectory
import io.github.beingnoability.uvuplayer.local.LocalDirectoryRepositoryProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.LocalTvHomeContentFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUEmptyPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.navigation.MediaBrowserRoute
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val RECENT_SEARCH_THRESHOLD = 15

private class RecentFocusState {
    var pendingRefocusIndex by mutableIntStateOf(-1)
    var pendingFocusEmptyAction by mutableStateOf(false)
    var launchingRecord by mutableStateOf(false)
    val emptyAction = FocusRequester()
    val searchInput = FocusRequester()
}

/**
 * 家电级「继续观看」页：
 * - 状态托管在 `HomeRoute` 级 [RecentPlayViewModel]，切换 Tab 零闪白转圈；
 * - Phone：首条未看完记录升格为 Continue Watching Hero 卡，其余为圆角卡片 + Snackbar 延迟撤销删除；
 * - Android TV：3 列 16:9 媒体大卡片网格，支持长按 / `Key.Menu` 呼出操作菜单（继续播放 / 从头播放 / 移除）。
 */
@Composable
fun RecentPlayScreen(
    onPlay: (PlayableMedia) -> Unit,
    playbackRepo: PlaybackRecordRepository,
    recentPlayViewModel: RecentPlayViewModel? = null,
    onNavigateToMediaSource: (() -> Unit)? = null,
    onOpenFolder: ((MediaBrowserRoute) -> Unit)? = null,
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
    val resolvedErrorMessage = uiState.errorMessage ?: uiState.errorMessageRes?.let { stringResource(it) }
    val allVisibleRecords = uiState.visibleRecords
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val showSearchEntry = allVisibleRecords.size >= RECENT_SEARCH_THRESHOLD || searchActive
    val visibleRecords = remember(allVisibleRecords, searchActive, searchQuery) {
        filterRecentRecords(allVisibleRecords, searchActive, searchQuery)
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
    val focusState = remember { RecentFocusState() }
    val cardFocusRequesters = remember(visibleRecords.map { it.media_key }) {
        List(visibleRecords.size) { FocusRequester() }
    }
    var showClearConfirm by remember { mutableStateOf(false) }
    var tvActionRecord by remember { mutableStateOf<PlaybackRecord?>(null) }
    var tvActionRecordIndex by remember { mutableIntStateOf(-1) }
    var savedLocalDirs by remember(context) { mutableStateOf<List<LocalDirectory>>(emptyList()) }
    LaunchedEffect(context, changeVersion) {
        savedLocalDirs = runSuspendCatching { LocalDirectoryRepositoryProvider.get(context).loadAll() }.getOrDefault(emptyList())
    }

    RecentPlayLifecycleAndFocusEffects(
        viewModel, changeVersion, isTv, searchActive, visibleRecords.size,
        onNavigateToMediaSource != null, focusState, cardFocusRequesters,
    )
    AppBackHandler(enabled = searchActive) {
        searchActive = false
        searchQuery = ""
        if (isTv) focusState.pendingRefocusIndex = 0
    }

    val toggleSearch: () -> Unit = {
        if (searchActive) {
            searchActive = false
            searchQuery = ""
        } else {
            searchActive = true
        }
    }
    val launchContext = RecentLaunchContext(
        scope = scope,
        uiContext = uiContext,
        viewModel = viewModel,
        snackbarHostState = snackbarHostState,
        isTv = isTv,
        focusState = focusState,
        onPlay = onPlay,
    )
    val launchRecord: (PlaybackRecord, Boolean) -> Unit = { rec, fromStart ->
        launchRecentRecordAsync(launchContext, rec, fromStart)
    }
    val recordActions = RecentRecordActions(
        onContinue = { launchRecord(it, false) },
        onPlayFromStart = { launchRecord(it, true) },
        onRemove = { scheduleRecentUndoableDelete(scope, uiContext, viewModel, snackbarHostState, it) },
        onOpenTvMenu = { record, index ->
            tvActionRecord = record
            tvActionRecordIndex = index
        },
        onNavigateToMediaSource = onNavigateToMediaSource,
        resolveFolderRoute = { rec -> if (onOpenFolder != null) resolveFolderRouteForRecord(rec, savedLocalDirs) else null },
        onOpenFolder = onOpenFolder,
        onPlayNextEpisode = { launchRecentNextEpisodeAsync(launchContext, it) },
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = if (isTv) Color.Transparent else MaterialTheme.colorScheme.background,
        topBar = {
            if (!isTv) {
                RecentPlayPhoneTopBar(showSearchEntry, searchActive, allVisibleRecords.isNotEmpty(), toggleSearch) {
                    showClearConfirm = true
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        RecentPlayScaffoldBody(
            padding = padding,
            isTv = isTv,
            nonTvGridColumns = nonTvGridColumns,
            loading = uiState.loading,
            allHasRecords = allVisibleRecords.isNotEmpty(),
            visibleRecords = visibleRecords,
            resolvedErrorMessage = resolvedErrorMessage,
            searchState = RecentSearchBarState(showSearchEntry, searchActive, searchQuery, toggleSearch, { searchQuery = it }) {
                showClearConfirm = true
            },
            focusState = focusState,
            cardFocusRequesters = cardFocusRequesters,
            thumbnailInfo = RecentThumbnailInfo(thumbnailStore, thumbVersion),
            actions = recordActions,
        )
    }

    RecentPlayDialogsHost(
        tvActionRecord = tvActionRecord,
        tvActionRecordIndex = tvActionRecordIndex,
        visibleCount = visibleRecords.size,
        showClearConfirm = showClearConfirm,
        focusState = focusState,
        viewModel = viewModel,
        actions = recordActions,
        onDismissTvAction = { tvActionRecord = null },
        onLaunchRecord = launchRecord,
        onDismissClearConfirm = { showClearConfirm = false },
    )
}

private fun filterRecentRecords(
    records: List<PlaybackRecord>,
    searchActive: Boolean,
    searchQuery: String,
): List<PlaybackRecord> {
    val kw = if (searchActive) searchQuery.trim() else ""
    if (kw.isEmpty()) return records
    return records.filter { rec ->
        rec.title.contains(kw, ignoreCase = true) || cleanMediaDisplayTitle(rec.title).contains(kw, ignoreCase = true)
    }
}

private data class RecentLaunchContext(
    val scope: CoroutineScope,
    val uiContext: Context,
    val viewModel: RecentPlayViewModel,
    val snackbarHostState: SnackbarHostState,
    val isTv: Boolean,
    val focusState: RecentFocusState,
    val onPlay: (PlayableMedia) -> Unit,
)

private fun launchRecentRecordAsync(
    ctx: RecentLaunchContext,
    record: PlaybackRecord,
    fromStart: Boolean,
) {
    if (ctx.focusState.launchingRecord) return
    ctx.focusState.launchingRecord = true
    ctx.scope.launch {
        val result = try {
            ctx.viewModel.flushPendingDeletes()
            ctx.viewModel.reportError(null)
            prepareRecentRecordLaunch(ctx.uiContext, record)
        } finally {
            ctx.focusState.launchingRecord = false
        }
        when (result) {
            is RecentRecordLaunchResult.Ready -> {
                if (fromStart) ctx.viewModel.resetProgressForRestart(record)
                ctx.onPlay(result.media)
            }
            is RecentRecordLaunchResult.Unavailable -> {
                ctx.snackbarHostState.currentSnackbarData?.dismiss()
                val snackbarResult = ctx.snackbarHostState.showSnackbar(
                    message = result.message,
                    actionLabel = if (!ctx.isTv) {
                        ctx.uiContext.localizedStringOrFallback(R.string.ui_recent_action_remove, "Remove item")
                    } else {
                        null
                    },
                    duration = SnackbarDuration.Short,
                )
                if (snackbarResult == SnackbarResult.ActionPerformed) {
                    scheduleRecentUndoableDelete(ctx.scope, ctx.uiContext, ctx.viewModel, ctx.snackbarHostState, record)
                }
            }
        }
    }
}

private fun launchRecentNextEpisodeAsync(
    ctx: RecentLaunchContext,
    record: PlaybackRecord,
) {
    ctx.scope.launch {
        ctx.viewModel.flushPendingDeletes()
        ctx.viewModel.reportError(null)
        when (val result = resolveNextEpisodeForRecentRecord(ctx.uiContext, record)) {
            is RecentNextEpisodeResult.Ready -> ctx.onPlay(result.media)
            RecentNextEpisodeResult.NoNextEpisode -> {
                ctx.snackbarHostState.currentSnackbarData?.dismiss()
                ctx.snackbarHostState.showSnackbar(
                    message = ctx.uiContext.localizedStringOrFallback(
                        R.string.ui_recent_no_next_episode,
                        "No next episode found in this folder",
                    ),
                    duration = SnackbarDuration.Short,
                )
            }
            is RecentNextEpisodeResult.Unavailable -> {
                ctx.snackbarHostState.currentSnackbarData?.dismiss()
                ctx.snackbarHostState.showSnackbar(
                    message = result.message,
                    duration = SnackbarDuration.Short,
                )
            }
        }
    }
}

private fun scheduleRecentUndoableDelete(
    scope: CoroutineScope,
    uiContext: Context,
    viewModel: RecentPlayViewModel,
    snackbarHostState: SnackbarHostState,
    record: PlaybackRecord,
) {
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

private data class RecentSearchBarState(
    val showEntry: Boolean,
    val active: Boolean,
    val query: String,
    val onToggle: () -> Unit,
    val onQueryChange: (String) -> Unit,
    val onRequestClear: () -> Unit,
)

private data class RecentThumbnailInfo(
    val store: PlaybackThumbnailStore,
    val version: Long,
)

private data class RecentRecordActions(
    val onContinue: (PlaybackRecord) -> Unit,
    val onPlayFromStart: (PlaybackRecord) -> Unit,
    val onRemove: (PlaybackRecord) -> Unit,
    val onOpenTvMenu: (PlaybackRecord, Int) -> Unit,
    val onNavigateToMediaSource: (() -> Unit)?,
    val resolveFolderRoute: (PlaybackRecord) -> MediaBrowserRoute? = { null },
    val onOpenFolder: ((MediaBrowserRoute) -> Unit)? = null,
    val onPlayNextEpisode: (PlaybackRecord) -> Unit = {},
)

@Composable
private fun RecentPlayScaffoldBody(
    padding: PaddingValues,
    isTv: Boolean,
    nonTvGridColumns: Int,
    loading: Boolean,
    allHasRecords: Boolean,
    visibleRecords: List<PlaybackRecord>,
    resolvedErrorMessage: String?,
    searchState: RecentSearchBarState,
    focusState: RecentFocusState,
    cardFocusRequesters: List<FocusRequester>,
    thumbnailInfo: RecentThumbnailInfo,
    actions: RecentRecordActions,
) {
    Column(modifier = Modifier.fillMaxSize().padding(padding)) {
        if (isTv) {
            RecentPlayTvHeader(
                hasRecords = allHasRecords,
                showSearchEntry = searchState.showEntry,
                searchActive = searchState.active,
                onToggleSearch = searchState.onToggle,
                onRequestClear = searchState.onRequestClear,
            )
        }
        if (searchState.active) {
            RecentPlaySearchField(
                isTv = isTv,
                searchQuery = searchState.query,
                onQueryChange = searchState.onQueryChange,
                searchInputFocusRequester = focusState.searchInput,
                downFocusRequester = cardFocusRequesters.firstOrNull(),
            )
        }
        if (resolvedErrorMessage != null && visibleRecords.isNotEmpty()) {
            Text(
                text = resolvedErrorMessage,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp, vertical = 6.dp),
            )
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                loading && visibleRecords.isEmpty() -> UvULoadingPlaceholder()
                visibleRecords.isEmpty() -> UvUEmptyPlaceholder(
                    title = if (searchState.active && searchState.query.isNotBlank()) {
                        stringResource(R.string.ui_recent_search_empty_title)
                    } else {
                        resolvedErrorMessage ?: stringResource(R.string.ui_recent_empty_title)
                    },
                    subtitle = stringResource(
                        if (searchState.active && searchState.query.isNotBlank()) {
                            R.string.ui_recent_search_empty_subtitle
                        } else {
                            R.string.ui_recent_empty_subtitle
                        },
                    ),
                    isErrorTitle = resolvedErrorMessage != null && !searchState.active,
                    actionLabel = when {
                        searchState.active && searchState.query.isNotBlank() -> stringResource(R.string.ui_recent_clear_filter)
                        actions.onNavigateToMediaSource != null -> stringResource(R.string.ui_recent_go_to_sources)
                        else -> null
                    },
                    actionButtonModifier = Modifier.focusRequester(focusState.emptyAction)
                        .then(if (isTv) LocalTvHomeContentFocusRequester.current?.let { Modifier.focusRequester(it) } ?: Modifier else Modifier),
                    onAction = if (searchState.active && searchState.query.isNotBlank()) {
                        { searchState.onQueryChange("") }
                    } else {
                        actions.onNavigateToMediaSource
                    },
                )
                isTv -> TvRecentPlayContent(
                    visibleRecords = visibleRecords,
                    thumbnailStore = thumbnailInfo.store,
                    thumbVersion = thumbnailInfo.version,
                    cardFocusRequesters = cardFocusRequesters,
                    onPlay = actions.onContinue,
                    onOpenMenu = actions.onOpenTvMenu,
                )
                else -> PhoneRecentPlayContent(
                    visibleRecords = visibleRecords,
                    columns = nonTvGridColumns,
                    thumbnailStore = thumbnailInfo.store,
                    thumbVersion = thumbnailInfo.version,
                    actions = actions,
                )
            }
        }
    }
}

@Composable
private fun RecentPlayDialogsHost(
    tvActionRecord: PlaybackRecord?,
    tvActionRecordIndex: Int,
    visibleCount: Int,
    showClearConfirm: Boolean,
    focusState: RecentFocusState,
    viewModel: RecentPlayViewModel,
    actions: RecentRecordActions,
    onDismissTvAction: () -> Unit,
    onLaunchRecord: (PlaybackRecord, Boolean) -> Unit,
    onDismissClearConfirm: () -> Unit,
) {
    tvActionRecord?.let { target ->
        val folderRoute = actions.resolveFolderRoute(target)
        val openFolderHandler = actions.onOpenFolder
        TvRecentRecordActionDialog(
            target = target,
            onDismiss = onDismissTvAction,
            onResume = {
                onDismissTvAction()
                onLaunchRecord(target, false)
            },
            onRestart = {
                onDismissTvAction()
                onLaunchRecord(target, true)
            },
            onRemove = {
                onDismissTvAction()
                if (visibleCount <= 1) {
                    focusState.pendingFocusEmptyAction = true
                } else {
                    focusState.pendingRefocusIndex = tvActionRecordIndex
                }
                viewModel.deleteImmediately(target.media_key)
            },
            onOpenFolder = if (folderRoute != null && openFolderHandler != null) {
                {
                    onDismissTvAction()
                    openFolderHandler(folderRoute)
                }
            } else {
                null
            },
            onPlayNextEpisode = if (isRecordEligibleForNextEpisode(target)) {
                {
                    onDismissTvAction()
                    actions.onPlayNextEpisode(target)
                }
            } else {
                null
            },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = onDismissClearConfirm,
            title = { Text(stringResource(R.string.ui_recent_clear_dialog_title)) },
            text = { Text(stringResource(R.string.ui_recent_clear_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDismissClearConfirm()
                        focusState.pendingFocusEmptyAction = true
                        viewModel.clearAll()
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_clear)) }
            },
            dismissButton = {
                TextButton(onClick = onDismissClearConfirm, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_cancel))
                }
            },
        )
    }
}

@Composable
private fun RecentPlayLifecycleAndFocusEffects(
    viewModel: RecentPlayViewModel,
    changeVersion: Long,
    isTv: Boolean,
    searchActive: Boolean,
    visibleCount: Int,
    hasNavigateToSources: Boolean,
    focusState: RecentFocusState,
    cardFocusRequesters: List<FocusRequester>,
) {
    LaunchedEffect(isTv, searchActive) {
        if (isTv && searchActive) {
            withFrameNanos { }
            runCatching { focusState.searchInput.requestFocus() }
        }
    }
    LaunchedEffect(viewModel, changeVersion) {
        viewModel.refresh()
    }
    // 切 Tab 或离开页面时立即冲刷未落盘的撤销删除队列
    DisposableEffect(viewModel) {
        onDispose { viewModel.flushPendingDeletes() }
    }
    LaunchedEffect(isTv, visibleCount, focusState.pendingFocusEmptyAction, focusState.pendingRefocusIndex) {
        if (!isTv) return@LaunchedEffect
        if (visibleCount == 0) {
            // 仅在删光最后一条或清空全部后落焦「前往媒体源」，首次空态进入不抢左侧 NavigationRail 首焦
            if (focusState.pendingFocusEmptyAction && hasNavigateToSources) {
                focusState.pendingFocusEmptyAction = false
                withFrameNanos { }
                runCatching { focusState.emptyAction.requestFocus() }
            }
            return@LaunchedEffect
        }
        focusState.pendingFocusEmptyAction = false
        if (focusState.pendingRefocusIndex >= 0) {
            val targetIdx = focusState.pendingRefocusIndex.coerceIn(0, visibleCount - 1)
            focusState.pendingRefocusIndex = -1
            withFrameNanos { }
            runCatching { cardFocusRequesters.getOrNull(targetIdx)?.requestFocus() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecentPlayPhoneTopBar(
    showSearchEntry: Boolean,
    searchActive: Boolean,
    hasRecords: Boolean,
    onToggleSearch: () -> Unit,
    onRequestClear: () -> Unit,
) {
    TopAppBar(
        title = { Text(stringResource(R.string.ui_tab_recent)) },
        windowInsets = TopAppBarDefaults.windowInsets,
        actions = {
            if (showSearchEntry) {
                IconButton(onClick = onToggleSearch) {
                    Icon(
                        imageVector = if (searchActive) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = stringResource(
                            if (searchActive) R.string.ui_recent_close_search_cd else R.string.ui_recent_search_cd,
                        ),
                    )
                }
            }
            if (hasRecords) {
                TextButton(onClick = onRequestClear) {
                    Text(stringResource(R.string.ui_action_clear))
                }
            }
        },
    )
}

@Composable
private fun RecentPlayTvHeader(
    hasRecords: Boolean,
    showSearchEntry: Boolean,
    searchActive: Boolean,
    onToggleSearch: () -> Unit,
    onRequestClear: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = stringResource(R.string.ui_tab_recent), style = MaterialTheme.typography.headlineMedium)
        if (hasRecords) {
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
                    TextButton(onClick = onToggleSearch, modifier = Modifier.tvFocusHighlight()) {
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
                TextButton(onClick = onRequestClear, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_clear_all))
                }
            }
        }
    }
}

@Composable
private fun RecentPlaySearchField(
    isTv: Boolean,
    searchQuery: String,
    onQueryChange: (String) -> Unit,
    searchInputFocusRequester: FocusRequester,
    downFocusRequester: FocusRequester?,
) {
    if (isTv) {
        TvFriendlyOutlinedTextField(
            value = searchQuery,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
                .focusRequester(searchInputFocusRequester),
            placeholder = { Text(stringResource(R.string.ui_recent_search_placeholder)) },
            config = TvTextFieldConfig(downFocusRequester = downFocusRequester),
        )
    } else {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onQueryChange,
            placeholder = { Text(stringResource(R.string.ui_recent_search_placeholder)) },
            singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { onQueryChange("") }) {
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

@Composable
private fun TvRecentPlayContent(
    visibleRecords: List<PlaybackRecord>,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    cardFocusRequesters: List<FocusRequester>,
    onPlay: (PlaybackRecord) -> Unit,
    onOpenMenu: (PlaybackRecord, Int) -> Unit,
) {
    val homeContentFocusRequester = LocalTvHomeContentFocusRequester.current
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
                onPlay = { onPlay(record) },
                onOpenMenu = { onOpenMenu(record, index) },
                modifier = (cardFocusRequesters.getOrNull(index)?.let { Modifier.focusRequester(it) } ?: Modifier)
                    .then(if (index == 0 && homeContentFocusRequester != null) Modifier.focusRequester(homeContentFocusRequester) else Modifier),
            )
        }
    }
}

@Composable
private fun PhoneRecentPlayContent(
    visibleRecords: List<PlaybackRecord>,
    columns: Int,
    thumbnailStore: PlaybackThumbnailStore,
    thumbVersion: Long,
    actions: RecentRecordActions,
) {
    val heroRecord = remember(visibleRecords) { selectHeroContinueRecord(visibleRecords) }
    val restRecords = remember(visibleRecords, heroRecord) {
        if (heroRecord == null) visibleRecords else visibleRecords.filterNot { it.media_key == heroRecord.media_key }
    }
    fun openFolderFor(rec: PlaybackRecord): (() -> Unit)? {
        val route = actions.resolveFolderRoute(rec) ?: return null
        val handler = actions.onOpenFolder ?: return null
        return { handler(route) }
    }
    fun playNextFor(rec: PlaybackRecord): (() -> Unit)? =
        if (isRecordEligibleForNextEpisode(rec)) ({ actions.onPlayNextEpisode(rec) }) else null

    if (columns > 1) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (heroRecord != null) {
                item(key = "hero:${heroRecord.media_key}", span = { GridItemSpan(maxLineSpan) }) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.fillMaxWidth().widthIn(max = 680.dp)) {
                            PhoneHeroContinueCard(
                                record = heroRecord,
                                thumbnailStore = thumbnailStore,
                                thumbVersion = thumbVersion,
                                onContinue = { actions.onContinue(heroRecord) },
                                onPlayFromStart = { actions.onPlayFromStart(heroRecord) },
                                onRemove = { actions.onRemove(heroRecord) },
                                onOpenFolder = openFolderFor(heroRecord),
                                onPlayNextEpisode = playNextFor(heroRecord),
                            )
                        }
                    }
                }
            }
            if (restRecords.isNotEmpty()) {
                item(key = "recent_list_header", span = { GridItemSpan(maxLineSpan) }) {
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
                        onContinue = { actions.onContinue(record) },
                        onPlayFromStart = { actions.onPlayFromStart(record) },
                        onRemove = { actions.onRemove(record) },
                        onOpenFolder = openFolderFor(record),
                        onPlayNextEpisode = playNextFor(record),
                    )
                }
            }
        }
    } else {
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
                        onContinue = { actions.onContinue(heroRecord) },
                        onPlayFromStart = { actions.onPlayFromStart(heroRecord) },
                        onRemove = { actions.onRemove(heroRecord) },
                        onOpenFolder = openFolderFor(heroRecord),
                        onPlayNextEpisode = playNextFor(heroRecord),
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
                        onContinue = { actions.onContinue(record) },
                        onPlayFromStart = { actions.onPlayFromStart(record) },
                        onRemove = { actions.onRemove(record) },
                        onOpenFolder = openFolderFor(record),
                        onPlayNextEpisode = playNextFor(record),
                    )
                }
            }
        }
    }
}
