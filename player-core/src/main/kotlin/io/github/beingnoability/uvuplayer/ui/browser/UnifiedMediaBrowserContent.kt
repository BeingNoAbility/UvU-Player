package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.components.UvUEmptyPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.formatBrowserDirectorySummary
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

@Composable
internal fun BrowserCredentialUnavailableView(
    message: String,
    isTv: Boolean,
    onExit: () -> Unit,
) {
    val backBtnFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { backBtnFocus.requestFocus() }
        }
    }
    AppBackHandler(onBack = onExit)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message.ifBlank { stringResource(R.string.ui_browser_credential_unavailable) })
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onExit,
                modifier = Modifier.focusRequester(backBtnFocus).tvFocusHighlight(),
            ) { Text(stringResource(R.string.ui_action_back)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserTopBar(
    display: BrowserDisplayConfig,
    effectiveStack: List<BrowserCrumb>,
    pinBarState: BrowserPinBarState?,
    showQuickJump: Boolean,
    runtime: BrowserNavigationRuntime,
    onToggleGridMode: () -> Unit,
    onOpenTvJump: () -> Unit,
) {
    val adapter = display.adapter
    val isTv = display.isTv
    val spacing = UvUDesignTokens.spacing
    val currentPath = effectiveStack.last().path
    TopAppBar(
        windowInsets = if (isTv) WindowInsets(0) else TopAppBarDefaults.windowInsets,
        modifier = if (isTv) {
            Modifier.padding(
                start = spacing.tvOverscanHorizontal,
                end = spacing.tvOverscanHorizontal,
                top = spacing.tvOverscanVertical,
            )
        } else {
            Modifier
        },
        title = {
            if (adapter.searchOverlayActive) {
                adapter.TopBarTitleInSearch(
                    currentPath = currentPath,
                    inputFocusRequester = runtime.focusHandles.searchInput,
                    downFocusRequester = runtime.focusHandles.searchFirstAction,
                )
            } else {
                Breadcrumb(
                    names = effectiveStack.map { it.name },
                    onNavigate = runtime.navigator::navigateToIndex,
                )
            }
        },
        navigationIcon = {
            IconButton(
                onClick = {
                    if (adapter.searchOverlayActive) adapter.onSearchBack() else runtime.navigator.popOrExit()
                },
                modifier = Modifier.focusRequester(runtime.focusHandles.back).tvFocusHighlight(),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_action_back))
            }
        },
        actions = {
            if (!adapter.searchOverlayActive) {
                IconButton(onClick = onToggleGridMode, modifier = Modifier.tvFocusHighlight()) {
                    Icon(
                        imageVector = if (display.browserGridMode) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                        contentDescription = stringResource(
                            if (display.browserGridMode) R.string.ui_browser_switch_list_cd else R.string.ui_browser_switch_grid_cd,
                        ),
                    )
                }
            }
            if (!adapter.searchOverlayActive && pinBarState != null) {
                IconButton(onClick = pinBarState.onToggle, modifier = Modifier.tvFocusHighlight()) {
                    Icon(
                        imageVector = if (pinBarState.isPinned) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        contentDescription = stringResource(
                            if (pinBarState.isPinned) R.string.ui_browser_unpin_folder_cd else R.string.ui_browser_pin_folder_cd,
                        ),
                        tint = if (pinBarState.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            if (showQuickJump) {
                IconButton(onClick = onOpenTvJump, modifier = Modifier.tvFocusHighlight()) {
                    Icon(Icons.Rounded.SortByAlpha, contentDescription = stringResource(R.string.ui_browser_quick_jump_cd))
                }
            }
            adapter.TopBarActions(currentPath)
        },
    )
}

@Composable
internal fun BrowserScaffoldContent(
    padding: PaddingValues,
    display: BrowserDisplayConfig,
    currentPath: String,
    dirState: BrowserDirectoryState,
    runtime: BrowserNavigationRuntime,
    fastIndex: BrowserFastIndex,
    snackbarHostState: SnackbarHostState,
    stalePinTarget: PinFolderTarget?,
    onRemoveStalePin: (PinFolderTarget) -> Unit,
    onPlay: (PlayableMedia) -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    val navUi = runtime.navUi
    Box(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        if (display.adapter.searchOverlayActive) {
            Box(
                modifier = if (display.isTv) {
                    Modifier.fillMaxSize().padding(
                        start = spacing.tvOverscanHorizontal,
                        end = spacing.tvOverscanHorizontal,
                        bottom = spacing.tvOverscanVertical,
                    )
                } else {
                    Modifier.fillMaxSize()
                },
            ) {
                display.adapter.SearchOverlayBody(
                    source = display.source,
                    currentPath = currentPath,
                    navigator = runtime.navigator,
                    firstActionFocusRequester = runtime.focusHandles.searchFirstAction,
                    onPlay = onPlay,
                )
            }
        } else {
            when {
                dirState.loading && (!dirState.pullRefreshRequested || dirState.entries == null) -> UvULoadingPlaceholder()
                dirState.error != null -> BrowserErrorView(
                    error = dirState.error.orEmpty(),
                    retryFocusRequester = runtime.focusHandles.retry,
                    stalePinTarget = stalePinTarget,
                    onRetry = { dirState.retryTrigger++ },
                    onRemoveStalePin = onRemoveStalePin,
                )
                else -> BrowserEntriesBody(
                    display = display,
                    currentPath = currentPath,
                    dirState = dirState,
                    runtime = runtime,
                    fastIndex = fastIndex,
                    snackbarHostState = snackbarHostState,
                    onPlay = onPlay,
                )
            }
        }
        if (display.isTv && navUi.showTvJumpDialog && fastIndex.useAlphabeticIndex) {
            TvAlphabeticJumpDialog(
                sections = fastIndex.sections,
                activeSectionIndex = fastIndex.activeSectionIndexFor(navUi.lastTvFocusedIndex),
                onSelect = { section ->
                    navUi.showTvJumpDialog = false
                    navUi.pendingTvFocusIndex = section.targetIndex
                },
                onDismiss = {
                    navUi.showTvJumpDialog = false
                    navUi.pendingTvFocusIndex = navUi.lastTvFocusedIndex
                },
            )
        }
    }
}

@Composable
private fun BrowserErrorView(
    error: String,
    retryFocusRequester: FocusRequester,
    stalePinTarget: PinFolderTarget?,
    onRetry: () -> Unit,
    onRemoveStalePin: (PinFolderTarget) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        UvUErrorPlaceholder(
            message = error,
            onRetry = onRetry,
            retryButtonModifier = Modifier.focusRequester(retryFocusRequester),
        )
        if (stalePinTarget != null) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { onRemoveStalePin(stalePinTarget) },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.ui_browser_remove_stale_pin)) }
        }
    }
}

@Composable
private fun BrowserEntriesBody(
    display: BrowserDisplayConfig,
    currentPath: String,
    dirState: BrowserDirectoryState,
    runtime: BrowserNavigationRuntime,
    fastIndex: BrowserFastIndex,
    snackbarHostState: SnackbarHostState,
    onPlay: (PlayableMedia) -> Unit,
) {
    val uiContext = LocalContext.current
    val appContext = uiContext.applicationContext
    val thumbnailStore = remember(appContext) { PlaybackThumbnailStoreProvider.get(appContext) }
    val scope = rememberCoroutineScope()
    val spacing = UvUDesignTokens.spacing
    val navUi = runtime.navUi
    val visibleEntries = dirState.entries.orEmpty()
    val folderCount = remember(visibleEntries) { visibleEntries.count { it.isDirectory } }
    val effectiveGridMode = display.browserGridMode && folderCount > 0
    var fileActionTarget by remember(currentPath) { mutableStateOf<MediaEntry?>(null) }
    val triggerCoverAndListRefresh: () -> Unit = {
        val dirKeys = visibleEntries.filter { it.isDirectory }.map { "${display.adapter.saveKey}|${it.path}" }
        scope.launch {
            navUi.coverRepo.clearNegativeCacheForKeys(dirKeys)
            navUi.coverRefreshVersion++
        }
        dirState.retryTrigger++
    }

    Column(Modifier.fillMaxSize()) {
        display.adapter.HeaderBanner(onRefresh = triggerCoverAndListRefresh)
        if (visibleEntries.isEmpty()) {
            UvUEmptyPlaceholder(
                title = display.adapter.emptyTitle.ifBlank { stringResource(R.string.ui_browser_empty_folder) },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            return@Column
        }
        val summaryText = formatBrowserDirectorySummary(
            context = uiContext,
            videoCount = visibleEntries.size - folderCount,
            folderCount = folderCount,
        )
        if (summaryText.isNotEmpty()) {
            val displaySummary = if (display.isTv && fastIndex.useAlphabeticIndex) {
                stringResource(
                    if (effectiveGridMode) R.string.ui_browser_tv_menu_jump_hint else R.string.ui_browser_tv_right_jump_hint,
                    summaryText,
                )
            } else {
                summaryText
            }
            Text(
                text = displaySummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(
                    start = if (display.isTv) spacing.tvOverscanHorizontal + 4.dp else 20.dp,
                    end = if (display.isTv) spacing.tvOverscanHorizontal else 20.dp,
                    top = 6.dp,
                    bottom = 4.dp,
                ),
            )
        }
        val listContentPadding = if (display.isTv) {
            PaddingValues(
                start = spacing.tvOverscanHorizontal,
                end = spacing.tvOverscanHorizontal,
                top = 6.dp,
                bottom = spacing.tvOverscanVertical,
            )
        } else {
            PaddingValues(
                start = 16.dp,
                end = if (fastIndex.showFastNavigation) 30.dp else 16.dp,
                top = 8.dp,
                bottom = 8.dp,
            )
        }
        val playbackCtx = BrowserPlaybackLaunchContext(
            scope = scope,
            uiContext = uiContext,
            display = display,
            dirState = dirState,
            navUi = navUi,
            snackbarHostState = snackbarHostState,
            onPlay = onPlay,
        )
        val onEntryClick: (Int, MediaEntry) -> Unit = { index, entry ->
            if (entry.isDirectory) {
                navUi.savedIndexByPath[currentPath] = if (display.isTv) index else runtime.scrollController.firstVisibleItemIndex
                runtime.navigator.push(display.adapter.buildChildCrumb(currentPath, entry))
            } else {
                launchBrowserEntryPlayback(playbackCtx, entry, visibleEntries)
            }
        }
        val tvKeyModifier = Modifier.tvFastNavKeys(
            enabled = display.isTv && fastIndex.showFastNavigation,
            useAlphabeticIndex = fastIndex.useAlphabeticIndex,
            effectiveGridMode = effectiveGridMode,
            lastIndex = visibleEntries.lastIndex,
            navUi = navUi,
            isFocusedItemDirectory = { visibleEntries.getOrNull(navUi.lastTvFocusedIndex)?.isDirectory == true },
        )
        val openFileMenu: (MediaEntry) -> Unit = { entry ->
            if (!entry.isDirectory) fileActionTarget = entry
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (display.isTv) {
                BrowserEntriesGridOrList(
                    entries = visibleEntries,
                    display = display,
                    progressMap = dirState.progressMap,
                    runtime = runtime,
                    listContentPadding = listContentPadding,
                    onEntryClick = onEntryClick,
                    onOpenFileMenu = openFileMenu,
                    modifier = tvKeyModifier,
                )
                TvBrowserPositionTrack(scrollController = runtime.scrollController, totalCount = fastIndex.totalCount)
            } else {
                // 仅包裹列表/网格，保持右侧 PhoneBrowserFastNavigator 位于外层 Box 同级上方，防拖拽索引栏误触发下拉刷新
                PullToRefreshBox(
                    isRefreshing = dirState.pullRefreshRequested && dirState.loading,
                    onRefresh = {
                        dirState.pullRefreshRequested = true
                        triggerCoverAndListRefresh()
                    },
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                ) {
                    BrowserEntriesGridOrList(
                        entries = visibleEntries,
                        display = display,
                        progressMap = dirState.progressMap,
                        runtime = runtime,
                        listContentPadding = listContentPadding,
                        onEntryClick = onEntryClick,
                        onOpenFileMenu = openFileMenu,
                        modifier = tvKeyModifier,
                    )
                }
                PhoneBrowserFastNavigator(scrollController = runtime.scrollController, fastIndex = fastIndex)
            }
        }
        fileActionTarget?.let { target ->
            BrowserFileActionDialogHost(
                target = target,
                visibleEntries = visibleEntries,
                playbackCtx = playbackCtx,
                thumbnailStore = thumbnailStore,
                onDismiss = { fileActionTarget = null },
            )
        }
    }
}

private data class BrowserPlaybackLaunchContext(
    val scope: kotlinx.coroutines.CoroutineScope,
    val uiContext: android.content.Context,
    val display: BrowserDisplayConfig,
    val dirState: BrowserDirectoryState,
    val navUi: BrowserNavUiState,
    val snackbarHostState: SnackbarHostState,
    val onPlay: (PlayableMedia) -> Unit,
)

@Composable
private fun BrowserFileActionDialogHost(
    target: MediaEntry,
    visibleEntries: List<MediaEntry>,
    playbackCtx: BrowserPlaybackLaunchContext,
    thumbnailStore: PlaybackThumbnailStore,
    onDismiss: () -> Unit,
) {
    val display = playbackCtx.display
    val dirState = playbackCtx.dirState
    val scope = playbackCtx.scope
    val mediaKey = display.adapter.mediaKeyFor(target)
    val existingRecord = dirState.progressMap[mediaKey]
    BrowserFileActionDialog(
        entry = target,
        playbackRecord = existingRecord,
        recordPlaybackHistory = display.recordPlaybackHistory,
        onPlayFromStart = {
            onDismiss()
            launchBrowserEntryPlayback(playbackCtx, target, visibleEntries, resetRecordBeforePlay = existingRecord)
        },
        onMarkWatched = {
            onDismiss()
            scope.launch {
                runSuspendCatching {
                    markBrowserEntryWatched(
                        entry = target,
                        mediaKey = mediaKey,
                        source = display.source,
                        existingRecord = existingRecord,
                        playbackRepository = display.playbackRepository,
                        recordPlaybackHistory = display.recordPlaybackHistory,
                    )
                }
            }
        },
        onMarkUnwatched = {
            onDismiss()
            scope.launch {
                runSuspendCatching {
                    markBrowserEntryUnwatched(
                        mediaKey = mediaKey,
                        playbackRepository = display.playbackRepository,
                        recordPlaybackHistory = display.recordPlaybackHistory,
                        thumbnailStore = thumbnailStore,
                    )
                }
            }
        },
        onDismiss = onDismiss,
    )
}

private fun launchBrowserEntryPlayback(
    ctx: BrowserPlaybackLaunchContext,
    entry: MediaEntry,
    visibleEntries: List<MediaEntry>,
    resetRecordBeforePlay: PlaybackRecord? = null,
) {
    if (ctx.dirState.playing) return
    ctx.dirState.playing = true
    ctx.navUi.coverRepo.cancelActiveProbes()
    ctx.scope.launch {
        val result = try {
            runSuspendCatching {
                val media = withContext(Dispatchers.IO) {
                    ctx.display.source.resolvePlayMediaWithQueue(entry, visibleEntries)
                }
                if (resetRecordBeforePlay != null) {
                    resetBrowserEntryProgressForRestart(
                        existingRecord = resetRecordBeforePlay,
                        playbackRepository = ctx.display.playbackRepository,
                        recordPlaybackHistory = ctx.display.recordPlaybackHistory,
                    )
                }
                media
            }
        } finally {
            ctx.dirState.playing = false
        }
        result.fold(
            onSuccess = ctx.onPlay,
            onFailure = { err ->
                if (err is FileNotFoundException || err is SecurityException) {
                    val fallbackMsg = if (err is FileNotFoundException) {
                        ctx.uiContext.localizedStringOrFallback(
                            R.string.player_err_media3_file_not_found,
                            "File not found or has been moved/deleted",
                        )
                    } else {
                        ctx.uiContext.localizedStringOrFallback(
                            R.string.player_err_media3_no_permission,
                            "Access denied: unable to read this file",
                        )
                    }
                    if (err is FileNotFoundException) {
                        ctx.dirState.pullRefreshRequested = true
                        ctx.dirState.retryTrigger++
                    }
                    ctx.snackbarHostState.currentSnackbarData?.dismiss()
                    ctx.snackbarHostState.showSnackbar(
                        message = err.message?.takeIf { it.isNotBlank() } ?: fallbackMsg,
                        duration = SnackbarDuration.Short,
                    )
                } else {
                    ctx.dirState.error = ctx.display.adapter.playErrorMessage.ifBlank {
                        ctx.uiContext.localizedStringOrFallback(
                            R.string.ui_browser_play_error,
                            "Failed to open media. Please refresh and retry",
                        )
                    }
                }
            },
        )
    }
}

private fun Modifier.tvFastNavKeys(
    enabled: Boolean,
    useAlphabeticIndex: Boolean,
    effectiveGridMode: Boolean,
    lastIndex: Int,
    navUi: BrowserNavUiState,
    isFocusedItemDirectory: () -> Boolean,
): Modifier {
    if (!enabled) return this
    return this.onPreviewKeyEvent { keyEvent ->
        if (keyEvent.type != KeyEventType.KeyDown || navUi.showTvJumpDialog) {
            return@onPreviewKeyEvent false
        }
        when (keyEvent.key) {
            Key.Menu -> if (keyEvent.nativeKeyEvent.repeatCount == 0 && useAlphabeticIndex && isFocusedItemDirectory()) {
                navUi.showTvJumpDialog = true
                true
            } else {
                false
            }
            Key.DirectionRight -> if (!effectiveGridMode && useAlphabeticIndex) {
                navUi.showTvJumpDialog = true
                true
            } else {
                false
            }
            Key.PageDown, Key.ChannelDown -> {
                val baseIdx = navUi.pendingTvFocusIndex ?: navUi.lastTvFocusedIndex
                navUi.pendingTvFocusIndex = (baseIdx + 10).coerceAtMost(lastIndex)
                true
            }
            Key.PageUp, Key.ChannelUp -> {
                val baseIdx = navUi.pendingTvFocusIndex ?: navUi.lastTvFocusedIndex
                navUi.pendingTvFocusIndex = (baseIdx - 10).coerceAtLeast(0)
                true
            }
            else -> false
        }
    }
}

@Composable
private fun BrowserEntriesGridOrList(
    entries: List<MediaEntry>,
    display: BrowserDisplayConfig,
    progressMap: Map<String, PlaybackRecord>,
    runtime: BrowserNavigationRuntime,
    listContentPadding: PaddingValues,
    onEntryClick: (Int, MediaEntry) -> Unit,
    onOpenFileMenu: (MediaEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navUi = runtime.navUi
    fun itemFocusModifier(index: Int): Modifier = when {
        index == navUi.pendingTvFocusIndex -> Modifier.focusRequester(runtime.focusHandles.jumpTarget)
        index == 0 -> Modifier.focusRequester(runtime.focusHandles.firstEntry)
        else -> Modifier
    }.then(
        if (display.isTv) {
            Modifier.onFocusChanged { st -> if (st.isFocused) navUi.lastTvFocusedIndex = index }
        } else {
            Modifier
        },
    )

    if (display.browserGridMode) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = if (display.isTv) 156.dp else 132.dp),
            state = navUi.gridState,
            modifier = Modifier.fillMaxSize().then(modifier),
            contentPadding = listContentPadding,
            horizontalArrangement = Arrangement.spacedBy(if (display.isTv) 14.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(if (display.isTv) 14.dp else 10.dp),
        ) {
            gridItemsIndexed(
                items = entries,
                key = { _, it -> "${if (it.isDirectory) "dir" else "file"}:${it.path}" },
                span = { _, entry -> if (entry.isDirectory) GridItemSpan(1) else GridItemSpan(maxLineSpan) },
            ) { index, entry ->
                val focusMod = itemFocusModifier(index)
                if (entry.isDirectory) {
                    FolderCoverCard(
                        entry = entry,
                        coverKey = "${display.adapter.saveKey}|${entry.path}",
                        source = display.source,
                        coverRepository = navUi.coverRepo,
                        refreshVersion = navUi.coverRefreshVersion,
                        resumeVersion = navUi.coverResumeVersion,
                        modifier = focusMod,
                        onClick = { onEntryClick(index, entry) },
                    )
                } else {
                    EntryRow(
                        entry = entry,
                        playbackRecord = progressMap[display.adapter.mediaKeyFor(entry)],
                        onOpenFileMenu = { onOpenFileMenu(entry) },
                        modifier = focusMod,
                        onClick = { onEntryClick(index, entry) },
                    )
                }
            }
        }
    } else {
        LazyColumn(
            state = navUi.listState,
            modifier = Modifier.fillMaxSize().then(modifier),
            contentPadding = listContentPadding,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                entries,
                key = { _, it -> "${if (it.isDirectory) "dir" else "file"}:${it.path}" },
            ) { index, entry ->
                EntryRow(
                    entry = entry,
                    playbackRecord = if (entry.isDirectory) null else progressMap[display.adapter.mediaKeyFor(entry)],
                    onOpenFileMenu = if (entry.isDirectory) null else ({ onOpenFileMenu(entry) }),
                    modifier = itemFocusModifier(index),
                    onClick = { onEntryClick(index, entry) },
                )
            }
        }
    }
}
