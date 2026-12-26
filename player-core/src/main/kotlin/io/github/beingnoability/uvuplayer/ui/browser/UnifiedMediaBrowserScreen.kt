package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BrowserFocusHandles {
    val back = FocusRequester()
    val firstEntry = FocusRequester()
    val jumpTarget = FocusRequester()
    val retry = FocusRequester()
    val searchInput = FocusRequester()
    val searchFirstAction = FocusRequester()
}

internal class BrowserDirectoryState {
    var rawEntries by mutableStateOf<List<MediaEntry>?>(null)
    var entries by mutableStateOf<List<MediaEntry>?>(null)
    var appliedSortKey by mutableStateOf<Any?>(null)
    var progressMap by mutableStateOf<Map<String, PlaybackRecord>>(emptyMap())
    var loadedProgressVersion by mutableStateOf<Pair<List<MediaEntry>, Long>?>(null)
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var playing by mutableStateOf(false)
    var retryTrigger by mutableIntStateOf(0)
    var pullRefreshRequested by mutableStateOf(false)
}

internal class BrowserNavUiState(
    val listState: LazyListState,
    val gridState: LazyGridState,
    val coverRepo: FolderCoverRepository,
) {
    var coverRefreshVersion by mutableIntStateOf(0)
    var coverResumeVersion by mutableIntStateOf(0)
    var showTvJumpDialog by mutableStateOf(false)
    var lastTvFocusedIndex by mutableIntStateOf(0)
    var pendingTvFocusIndex by mutableStateOf<Int?>(null)
    val savedIndexByPath = mutableMapOf<String, Int>()
}

internal class BrowserDisplayConfig(
    val source: MediaSource,
    val adapter: MediaBrowserAdapter,
    val isTv: Boolean,
    val browserGridMode: Boolean,
    val playbackRepository: PlaybackRecordRepository? = null,
    val recordPlaybackHistory: Boolean = true,
)

internal class BrowserNavigationRuntime(
    val navigator: BrowserNavigator,
    val navUi: BrowserNavUiState,
    val focusHandles: BrowserFocusHandles,
    val scrollController: BrowserScrollController,
)

internal data class BrowserPinBarState(
    val isPinned: Boolean,
    val onToggle: () -> Unit,
)

@Composable
fun UnifiedMediaBrowserScreen(
    source: MediaSource,
    adapter: MediaBrowserAdapter,
    playbackRepository: PlaybackRecordRepository? = null,
    onPlay: (PlayableMedia) -> Unit,
    onExit: () -> Unit,
) {
    DisposableEffect(source) {
        onDispose { runCatching { source.close() } }
    }

    val isTv = rememberIsTvDevice()
    val appContext = LocalContext.current.applicationContext
    if (adapter.credentialUnavailable) {
        BrowserCredentialUnavailableView(adapter.credentialUnavailableMessage, isTv, onExit)
        return
    }

    val scope = rememberCoroutineScope()
    val settingsRepo = remember(appContext) { SettingsRepositoryProvider.get(appContext) }
    val settingsState by settingsRepo.state.collectAsStateWithLifecycle()
    val browserGridMode = settingsState.browser.gridMode

    val focusHandles = remember { BrowserFocusHandles() }
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val coverRepo = remember(appContext) { FolderCoverRepositoryProvider.get(appContext) }
    val navUi = remember(adapter.saveKey, listState, gridState, coverRepo) {
        BrowserNavUiState(listState, gridState, coverRepo)
    }
    BindCoverLifecycle(coverRepo, navUi)

    var pathStack by rememberSaveable(adapter.saveKey, stateSaver = BrowserCrumbListSaver) {
        mutableStateOf(adapter.initialStack)
    }
    var isForwardNavigation by remember(adapter.saveKey) { mutableStateOf(true) }
    val currentStackState = rememberUpdatedState(pathStack)
    val onExitState = rememberUpdatedState(onExit)
    val navigator = remember(adapter.saveKey) {
        BrowserNavigator(
            getStack = { currentStackState.value },
            updateStack = { next, forward ->
                isForwardNavigation = forward
                pathStack = next
            },
            onExitRoot = { onExitState.value() },
        )
    }
    val effectiveStack = pathStack.ifEmpty { adapter.initialStack }
    val currentCrumb = effectiveStack.last()
    val currentPinTarget = remember(adapter, effectiveStack) { adapter.pinTargetFor(effectiveStack) }
    val pinRepo = remember(appContext) { PinnedFolderRepositoryImpl.get(appContext) }
    val pinBarState = rememberBrowserPinBarState(pinRepo, currentPinTarget)

    val scrollController: BrowserScrollController = remember(browserGridMode, listState, gridState) {
        if (browserGridMode) LazyGridBrowserScrollController(gridState) else LazyListBrowserScrollController(listState)
    }
    val display = remember(source, adapter, isTv, browserGridMode, playbackRepository, settingsState.appearance.recordPlaybackHistory) {
        BrowserDisplayConfig(
            source = source,
            adapter = adapter,
            isTv = isTv,
            browserGridMode = browserGridMode,
            playbackRepository = playbackRepository,
            recordPlaybackHistory = settingsState.appearance.recordPlaybackHistory,
        )
    }
    val runtime = remember(navigator, navUi, focusHandles, scrollController) {
        BrowserNavigationRuntime(navigator, navUi, focusHandles, scrollController)
    }
    val dirState = rememberBrowserDirectoryState(
        display = display,
        effectiveStack = effectiveStack,
        isForwardNavigation = isForwardNavigation,
        runtime = runtime,
        playbackRepository = playbackRepository,
        recordPlaybackHistory = settingsState.appearance.recordPlaybackHistory,
    )
    val fastIndex by produceState(BrowserFastIndex.EMPTY, dirState.entries, adapter.indexOrder) {
        val current = dirState.entries
        value = if (current.isNullOrEmpty() || current.size < BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV) {
            BrowserFastIndex.EMPTY
        } else {
            withContext(Dispatchers.Default) { BrowserFastIndexBuilder.build(current, adapter.indexOrder) }
        }
    }

    BrowserFocusAndScrollEffects(display, currentCrumb.path, isForwardNavigation, dirState, runtime)
    AppBackHandler {
        when {
            navUi.showTvJumpDialog -> {
                navUi.showTvJumpDialog = false
                navUi.pendingTvFocusIndex = navUi.lastTvFocusedIndex
            }
            adapter.searchOverlayActive -> adapter.onSearchBack()
            else -> navigator.popOrExit()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            BrowserTopBar(
                display = display,
                effectiveStack = effectiveStack,
                pinBarState = pinBarState,
                showQuickJump = isTv && !adapter.searchOverlayActive && !dirState.loading && fastIndex.useAlphabeticIndex,
                runtime = runtime,
                onToggleGridMode = {
                    val nextMode = !browserGridMode
                    scope.launch { settingsRepo.update { it.copy(browser = it.browser.copy(gridMode = nextMode)) } }
                },
                onOpenTvJump = { navUi.showTvJumpDialog = true },
            )
        },
    ) { padding ->
        BrowserScaffoldContent(
            padding = padding,
            display = display,
            currentPath = currentCrumb.path,
            dirState = dirState,
            runtime = runtime,
            fastIndex = fastIndex,
            snackbarHostState = snackbarHostState,
            stalePinTarget = currentPinTarget.takeIf { adapter.openedViaPinnedFolder && pinBarState?.isPinned == true },
            onRemoveStalePin = { target ->
                scope.launch {
                    runSuspendCatching { pinRepo.unpin(target.providerId, target.sourceId, target.folderPath) }
                    onExit()
                }
            },
            onPlay = onPlay,
        )
    }
}

@Composable
private fun rememberBrowserPinBarState(
    pinRepo: PinnedFolderRepositoryImpl,
    currentPinTarget: PinFolderTarget?,
): BrowserPinBarState? {
    val scope = rememberCoroutineScope()
    val pinChangeVersion by pinRepo.changeVersion.collectAsStateWithLifecycle()
    var isPinned by remember(currentPinTarget) { mutableStateOf(false) }
    LaunchedEffect(pinRepo, currentPinTarget, pinChangeVersion) {
        isPinned = if (currentPinTarget != null) {
            runSuspendCatching {
                pinRepo.isPinned(currentPinTarget.providerId, currentPinTarget.sourceId, currentPinTarget.folderPath)
            }.getOrDefault(false)
        } else {
            false
        }
    }
    return currentPinTarget?.let { target ->
        BrowserPinBarState(
            isPinned = isPinned,
            onToggle = {
                scope.launch {
                    runSuspendCatching {
                        if (isPinned) {
                            pinRepo.unpin(target.providerId, target.sourceId, target.folderPath)
                        } else {
                            pinRepo.pin(target.providerId, target.sourceId, target.folderPath, target.displayName)
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun BindCoverLifecycle(
    coverRepo: FolderCoverRepository,
    navUi: BrowserNavUiState,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, coverRepo, navUi) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> coverRepo.cancelActiveProbes()
                Lifecycle.Event.ON_START -> navUi.coverResumeVersion++
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            coverRepo.cancelActiveProbes()
        }
    }
}

@Composable
private fun rememberBrowserDirectoryState(
    display: BrowserDisplayConfig,
    effectiveStack: List<BrowserCrumb>,
    isForwardNavigation: Boolean,
    runtime: BrowserNavigationRuntime,
    playbackRepository: PlaybackRecordRepository?,
    recordPlaybackHistory: Boolean,
): BrowserDirectoryState {
    val adapter = display.adapter
    val source = display.source
    val state = remember(adapter.saveKey) { BrowserDirectoryState() }
    val currentCrumb = effectiveStack.last()
    val currentAdapter by rememberUpdatedState(adapter)
    val playbackChangeVersion = playbackRepository?.changeVersion?.collectAsStateWithLifecycle()?.value ?: 0L
    var lastLoadedPath by remember(source) { mutableStateOf<String?>(null) }

    // 目录加载时顺带执行一次进度查询，并缓存原始条目以支持后续零网络原地重排
    LaunchedEffect(source, currentCrumb.path, state.retryTrigger, adapter.loadKey) {
        val preserveForPullRefresh = state.pullRefreshRequested &&
            state.entries != null && lastLoadedPath == currentCrumb.path
        state.loading = true
        state.error = null
        if (!preserveForPullRefresh) {
            state.rawEntries = null
            state.entries = null
            state.appliedSortKey = null
            state.progressMap = emptyMap()
            state.loadedProgressVersion = null
        }
        val versionBeforeQuery = playbackRepository?.changeVersion?.value ?: 0L
        runSuspendCatching {
            val loadedRaw = currentAdapter.loadEntries(source, currentCrumb.path)
            val activeSortKey = currentAdapter.sortKey
            val sorted = currentAdapter.transformEntries(loadedRaw)
            val keys = sorted.filterNot { it.isDirectory }.map(currentAdapter::mediaKeyFor)
            val progress = if (recordPlaybackHistory && playbackRepository != null && keys.isNotEmpty()) {
                runSuspendCatching {
                    PlaybackProgressWriter.default.flush()
                    playbackRepository.getByMediaKeys(keys)
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            QuadLoadResult(loadedRaw, sorted, activeSortKey, progress, versionBeforeQuery)
        }.onSuccess { result ->
            lastLoadedPath = currentCrumb.path
            state.rawEntries = result.raw
            state.entries = result.sorted
            state.appliedSortKey = result.sortKey
            state.progressMap = result.progress
            state.loadedProgressVersion = result.sorted to result.versionAtLoad
            state.loading = false
            state.pullRefreshRequested = false
            currentAdapter.onEntriesLoaded(effectiveStack, result.sorted, isForwardNavigation, runtime.navigator)
        }.onFailure { err ->
            state.error = currentAdapter.formatLoadError(err)
            state.loading = false
            state.pullRefreshRequested = false
        }
    }

    // 排序预设切换时仅在后台对已缓存原始条目就地重排：零网络请求、零 Loading 闪烁、不重触自动进季
    LaunchedEffect(state.rawEntries, adapter.sortKey) {
        val raw = state.rawEntries ?: return@LaunchedEffect
        val targetSortKey = adapter.sortKey
        if (state.appliedSortKey == targetSortKey) return@LaunchedEffect
        val reordered = runSuspendCatching { currentAdapter.transformEntries(raw) }.getOrNull() ?: return@LaunchedEffect
        state.entries = reordered
        state.appliedSortKey = targetSortKey
        state.loadedProgressVersion = reordered to playbackChangeVersion
        runtime.navUi.listState.scrollToItem(0)
        runtime.navUi.gridState.scrollToItem(0)
    }

    // 仅在播放返回导致 changeVersion 变化或历史记录开关切换时增量重查/清空当前目录进度
    LaunchedEffect(playbackRepository, playbackChangeVersion, state.entries, recordPlaybackHistory) {
        if (!recordPlaybackHistory) {
            state.progressMap = emptyMap()
            state.loadedProgressVersion = null
            return@LaunchedEffect
        }
        val repo = playbackRepository ?: return@LaunchedEffect
        val current = state.entries ?: return@LaunchedEffect
        if (current.isEmpty()) {
            state.progressMap = emptyMap()
            return@LaunchedEffect
        }
        val recorded = state.loadedProgressVersion
        if (recorded != null && recorded.first === current && recorded.second == playbackChangeVersion) {
            return@LaunchedEffect
        }
        val keys = current.filterNot { it.isDirectory }.map(adapter::mediaKeyFor)
        if (keys.isEmpty()) {
            state.progressMap = emptyMap()
            state.loadedProgressVersion = current to playbackChangeVersion
            return@LaunchedEffect
        }
        state.progressMap = runSuspendCatching {
            PlaybackProgressWriter.default.flush()
            repo.getByMediaKeys(keys)
        }.getOrDefault(state.progressMap)
        state.loadedProgressVersion = current to playbackChangeVersion
    }

    return state
}

@Composable
private fun BrowserFocusAndScrollEffects(
    display: BrowserDisplayConfig,
    currentPath: String,
    isForwardNavigation: Boolean,
    dirState: BrowserDirectoryState,
    runtime: BrowserNavigationRuntime,
) {
    val navUi = runtime.navUi
    val focusHandles = runtime.focusHandles
    var previousGridMode by remember(display.adapter.saveKey) { mutableStateOf(display.browserGridMode) }
    LaunchedEffect(display.browserGridMode) {
        if (previousGridMode != display.browserGridMode) {
            val anchor = if (previousGridMode) navUi.gridState.firstVisibleItemIndex else navUi.listState.firstVisibleItemIndex
            previousGridMode = display.browserGridMode
            if (display.browserGridMode) navUi.gridState.scrollToItem(anchor) else navUi.listState.scrollToItem(anchor)
        }
    }

    LaunchedEffect(currentPath) {
        navUi.showTvJumpDialog = false
        navUi.pendingTvFocusIndex = null
        navUi.lastTvFocusedIndex = 0
        if (isForwardNavigation || !navUi.savedIndexByPath.containsKey(currentPath)) {
            navUi.listState.scrollToItem(0)
            navUi.gridState.scrollToItem(0)
        }
    }

    LaunchedEffect(navUi.pendingTvFocusIndex, display.browserGridMode) {
        val target = navUi.pendingTvFocusIndex ?: return@LaunchedEffect
        val size = dirState.entries?.size ?: 0
        if (target !in 0 until size) {
            navUi.pendingTvFocusIndex = null
            return@LaunchedEffect
        }
        runtime.scrollController.scrollToItem(target)
        withFrameNanos { }
        withFrameNanos { }
        if (runCatching { focusHandles.jumpTarget.requestFocus() }.isFailure) {
            withFrameNanos { }
            runCatching { focusHandles.jumpTarget.requestFocus() }
        }
        navUi.pendingTvFocusIndex = null
    }

    LaunchedEffect(display.isTv, display.adapter.searchOverlayActive) {
        if (display.isTv && display.adapter.searchOverlayActive) {
            withFrameNanos { }
            runCatching { focusHandles.searchInput.requestFocus() }
        }
    }

    LaunchedEffect(
        display.isTv,
        dirState.loading,
        dirState.error,
        currentPath,
        dirState.entries?.size,
        display.adapter.searchOverlayActive,
    ) {
        if (dirState.loading || display.adapter.searchOverlayActive) return@LaunchedEffect
        val loadedEntries = dirState.entries
        if (!isForwardNavigation && !loadedEntries.isNullOrEmpty()) {
            val savedIdx = navUi.savedIndexByPath.remove(currentPath)
            if (savedIdx != null && savedIdx > 0) {
                val clamped = savedIdx.coerceIn(0, loadedEntries.lastIndex)
                if (display.isTv) {
                    navUi.lastTvFocusedIndex = clamped
                    navUi.pendingTvFocusIndex = clamped
                } else {
                    runtime.scrollController.scrollToItem(clamped)
                }
                return@LaunchedEffect
            }
        }
        if (!display.isTv) return@LaunchedEffect
        withFrameNanos { }
        when {
            dirState.error != null -> runCatching { focusHandles.retry.requestFocus() }
            !loadedEntries.isNullOrEmpty() -> {
                if (runCatching { focusHandles.firstEntry.requestFocus() }.isFailure) {
                    withFrameNanos { }
                    runCatching { focusHandles.firstEntry.requestFocus() }
                }
            }
            loadedEntries != null -> runCatching { focusHandles.back.requestFocus() }
        }
    }
}

private data class QuadLoadResult(
    val raw: List<MediaEntry>,
    val sorted: List<MediaEntry>,
    val sortKey: Any,
    val progress: Map<String, PlaybackRecord>,
    val versionAtLoad: Long,
)
