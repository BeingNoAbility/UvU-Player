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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.platform.LocalContext
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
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

@Immutable
data class BrowserCrumb(val path: String, val name: String)

@Immutable
data class PinFolderTarget(
    val providerId: String,
    val sourceId: String,
    val folderPath: String,
    val displayName: String,
)

internal val BrowserCrumbListSaver = listSaver<List<BrowserCrumb>, String>(
    save = { it.flatMap { c -> listOf(c.path, c.name) } },
    restore = { it.chunked(2).map { c -> BrowserCrumb(c[0], c[1]) } },
)

class BrowserNavigator internal constructor(
    private val getStack: () -> List<BrowserCrumb>,
    private val updateStack: (List<BrowserCrumb>, Boolean) -> Unit,
    private val onExitRoot: () -> Unit,
) {
    val currentPath: String get() = getStack().last().path

    fun push(crumb: BrowserCrumb) {
        updateStack(getStack() + crumb, true)
    }

    fun popOrExit() {
        val stack = getStack()
        if (stack.size > 1) {
            updateStack(stack.dropLast(1), false)
        } else {
            onExitRoot()
        }
    }

    fun navigateToIndex(index: Int) {
        val stack = getStack()
        if (index in stack.indices && index < stack.lastIndex) {
            updateStack(stack.subList(0, index + 1).toList(), false)
        }
    }

    fun replaceStack(newStack: List<BrowserCrumb>, isForward: Boolean) {
        if (newStack.isNotEmpty()) {
            updateStack(newStack, isForward)
        }
    }
}

interface MediaBrowserAdapter {
    val saveKey: String
    val loadKey: Any get() = Unit
    /** 仅触发本地后台重排的键（如排序预设），变化时不重发网络请求也不触发自动进季。 */
    val sortKey: Any get() = Unit
    /** 当前排序形态，驱动大目录系统语言快速索引 / 比例滚动轴自适应切换。 */
    val indexOrder: BrowserIndexOrder get() = BrowserIndexOrder.DIRS_FIRST_NAME_ASC
    val initialStack: List<BrowserCrumb>
    val credentialUnavailable: Boolean get() = false
    val credentialUnavailableMessage: String get() = ""
    val emptyTitle: String get() = ""
    val playErrorMessage: String get() = ""
    val searchOverlayActive: Boolean get() = false
    val openedViaPinnedFolder: Boolean get() = false

    fun pinTargetFor(stack: List<BrowserCrumb>): PinFolderTarget? = null

    fun mediaKeyFor(entry: MediaEntry): String

    fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
        BrowserCrumb(entry.path, entry.name)

    suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
        source.listFolder(path)

    /** 对当前已加载原始条目执行后台就地排序/变换（零网络请求）。 */
    suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> = rawEntries

    fun formatLoadError(error: Throwable): String =
        error.message ?: error.toString()

    fun onEntriesLoaded(
        stack: List<BrowserCrumb>,
        entries: List<MediaEntry>,
        isForwardNavigation: Boolean,
        navigator: BrowserNavigator,
    ) = Unit

    fun onSearchBack() = Unit

    @Composable
    fun TopBarTitleInSearch(
        currentPath: String,
        inputFocusRequester: FocusRequester,
        downFocusRequester: FocusRequester,
    ) = Unit

    @Composable
    fun TopBarActions(currentPath: String) = Unit

    @Composable
    fun SearchOverlayBody(
        source: MediaSource,
        currentPath: String,
        navigator: BrowserNavigator,
        firstActionFocusRequester: FocusRequester,
        onPlay: (PlayableMedia) -> Unit,
    ) = Unit

    @Composable
    fun HeaderBanner(onRefresh: () -> Unit) = Unit
}

@OptIn(ExperimentalMaterial3Api::class)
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
    val uiContext = LocalContext.current
    val appContext = uiContext.applicationContext
    val pinRepo = remember(appContext) { PinnedFolderRepositoryImpl.get(appContext) }
    val pinChangeVersion by pinRepo.changeVersion.collectAsStateWithLifecycle()
    val spacing = UvUDesignTokens.spacing
    if (adapter.credentialUnavailable) {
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
                Text(
                    adapter.credentialUnavailableMessage.ifBlank {
                        stringResource(R.string.ui_browser_credential_unavailable)
                    },
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onExit,
                    modifier = Modifier.focusRequester(backBtnFocus).tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_back)) }
            }
        }
        return
    }

    val scope = rememberCoroutineScope()
    val backFocusRequester = remember { FocusRequester() }
    val firstEntryFocusRequester = remember { FocusRequester() }
    val jumpTargetFocusRequester = remember { FocusRequester() }
    val retryFocusRequester = remember { FocusRequester() }
    val searchInputFocusRequester = remember { FocusRequester() }
    val searchFirstActionFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val coverRepo = remember(appContext) { FolderCoverRepositoryProvider.get(appContext) }
    var coverRefreshVersion by remember(adapter.saveKey) { mutableIntStateOf(0) }
    var coverResumeVersion by remember(adapter.saveKey) { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, coverRepo) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> coverRepo.cancelActiveProbes()
                Lifecycle.Event.ON_START -> coverResumeVersion++
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            coverRepo.cancelActiveProbes()
        }
    }
    var showTvJumpDialog by remember(adapter.saveKey) { mutableStateOf(false) }
    var lastTvFocusedIndex by remember(adapter.saveKey) { mutableIntStateOf(0) }
    var pendingTvFocusIndex by remember(adapter.saveKey) { mutableStateOf<Int?>(null) }
    val savedIndexByPath = remember(adapter.saveKey) { mutableMapOf<String, Int>() }
    var pullRefreshRequested by remember(adapter.saveKey) { mutableStateOf(false) }

    var pathStack by rememberSaveable(adapter.saveKey, stateSaver = BrowserCrumbListSaver) {
        mutableStateOf(adapter.initialStack)
    }
    var isForwardNavigation by remember(adapter.saveKey) { mutableStateOf(true) }
    val currentStackState = rememberUpdatedState(pathStack)
    val onExitState = rememberUpdatedState(onExit)
    val currentAdapter by rememberUpdatedState(adapter)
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
    var isCurrentFolderPinned by remember(currentPinTarget) { mutableStateOf(false) }
    LaunchedEffect(pinRepo, currentPinTarget, pinChangeVersion) {
        val target = currentPinTarget
        isCurrentFolderPinned = if (target != null) {
            runSuspendCatching {
                pinRepo.isPinned(target.providerId, target.sourceId, target.folderPath)
            }.getOrDefault(false)
        } else {
            false
        }
    }

    var rawEntries by remember(adapter.saveKey) { mutableStateOf<List<MediaEntry>?>(null) }
    var entries by remember(adapter.saveKey) { mutableStateOf<List<MediaEntry>?>(null) }
    var appliedSortKey by remember(adapter.saveKey) { mutableStateOf<Any?>(null) }
    var progressMap by remember(adapter.saveKey) { mutableStateOf<Map<String, PlaybackRecord>>(emptyMap()) }
    var loadedProgressVersion by remember(adapter.saveKey) { mutableStateOf<Pair<List<MediaEntry>, Long>?>(null) }
    var loading by remember(adapter.saveKey) { mutableStateOf(true) }
    var error by remember(adapter.saveKey) { mutableStateOf<String?>(null) }
    var playing by remember(adapter.saveKey) { mutableStateOf(false) }
    var retryTrigger by remember(adapter.saveKey) { mutableIntStateOf(0) }

    val playbackChangeVersion = playbackRepository?.changeVersion?.collectAsStateWithLifecycle()?.value ?: 0L
    val settingsRepo = remember(appContext) { SettingsRepositoryProvider.get(appContext) }
    val settingsState by settingsRepo.state.collectAsStateWithLifecycle()
    val recordPlaybackHistory = settingsState.appearance.recordPlaybackHistory
    val browserGridMode = settingsState.browser.gridMode
    val scrollController: BrowserScrollController = remember(browserGridMode, listState, gridState) {
        if (browserGridMode) LazyGridBrowserScrollController(gridState) else LazyListBrowserScrollController(listState)
    }
    var previousGridMode by remember(adapter.saveKey) { mutableStateOf(browserGridMode) }
    LaunchedEffect(browserGridMode) {
        if (previousGridMode != browserGridMode) {
            val anchor = if (previousGridMode) gridState.firstVisibleItemIndex else listState.firstVisibleItemIndex
            previousGridMode = browserGridMode
            if (browserGridMode) {
                gridState.scrollToItem(anchor)
            } else {
                listState.scrollToItem(anchor)
            }
        }
    }
    val fastIndex by produceState(
        initialValue = BrowserFastIndex.EMPTY,
        key1 = entries,
        key2 = adapter.indexOrder,
    ) {
        val current = entries
        value = if (current.isNullOrEmpty() || current.size < BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV) {
            BrowserFastIndex.EMPTY
        } else {
            withContext(Dispatchers.Default) {
                BrowserFastIndexBuilder.build(current, adapter.indexOrder)
            }
        }
    }

    // 切换目录时关闭 TV 快速跳转浮层；仅前进导航立即归零，返回导航等待加载后恢复上次行焦点/滚动位置
    LaunchedEffect(currentCrumb.path) {
        showTvJumpDialog = false
        pendingTvFocusIndex = null
        lastTvFocusedIndex = 0
        if (isForwardNavigation || !savedIndexByPath.containsKey(currentCrumb.path)) {
            listState.scrollToItem(0)
            gridState.scrollToItem(0)
        }
    }

    // TV 端快速跳转/翻页后将 D-Pad 焦点精准落至目标行（等待浮层关闭与目标行挂载双帧）
    LaunchedEffect(pendingTvFocusIndex, browserGridMode) {
        val target = pendingTvFocusIndex ?: return@LaunchedEffect
        val size = entries?.size ?: 0
        if (target !in 0 until size) {
            pendingTvFocusIndex = null
            return@LaunchedEffect
        }
        scrollController.scrollToItem(target)
        withFrameNanos { }
        withFrameNanos { }
        if (runCatching { jumpTargetFocusRequester.requestFocus() }.isFailure) {
            withFrameNanos { }
            runCatching { jumpTargetFocusRequester.requestFocus() }
        }
        pendingTvFocusIndex = null
    }

    // 目录加载时顺带执行一次进度查询，并缓存原始条目以支持后续零网络原地重排
    var lastLoadedPath by remember(source) { mutableStateOf<String?>(null) }
    LaunchedEffect(source, currentCrumb.path, retryTrigger, adapter.loadKey) {
        val preserveForPullRefresh = pullRefreshRequested && entries != null && lastLoadedPath == currentCrumb.path
        loading = true
        error = null
        if (!preserveForPullRefresh) {
            rawEntries = null
            entries = null
            appliedSortKey = null
            progressMap = emptyMap()
            loadedProgressVersion = null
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
            rawEntries = result.raw
            entries = result.sorted
            appliedSortKey = result.sortKey
            progressMap = result.progress
            loadedProgressVersion = result.sorted to result.versionAtLoad
            loading = false
            pullRefreshRequested = false
            currentAdapter.onEntriesLoaded(effectiveStack, result.sorted, isForwardNavigation, navigator)
        }.onFailure { err ->
            error = currentAdapter.formatLoadError(err)
            loading = false
            pullRefreshRequested = false
        }
    }

    // 排序预设切换时仅在后台对已缓存原始条目就地重排：零网络请求、零 Loading 闪烁、不重触自动进季
    LaunchedEffect(rawEntries, adapter.sortKey) {
        val raw = rawEntries ?: return@LaunchedEffect
        val targetSortKey = adapter.sortKey
        if (appliedSortKey == targetSortKey) return@LaunchedEffect
        val reordered = runSuspendCatching { currentAdapter.transformEntries(raw) }.getOrNull() ?: return@LaunchedEffect
        entries = reordered
        appliedSortKey = targetSortKey
        loadedProgressVersion = reordered to playbackChangeVersion
        listState.scrollToItem(0)
        gridState.scrollToItem(0)
    }

    // 仅在播放返回导致 changeVersion 变化或历史记录开关切换时增量重查/清空当前目录进度
    LaunchedEffect(playbackRepository, playbackChangeVersion, entries, recordPlaybackHistory) {
        if (!recordPlaybackHistory) {
            progressMap = emptyMap()
            loadedProgressVersion = null
            return@LaunchedEffect
        }
        val repo = playbackRepository ?: return@LaunchedEffect
        val current = entries ?: return@LaunchedEffect
        if (current.isEmpty()) {
            progressMap = emptyMap()
            return@LaunchedEffect
        }
        val recorded = loadedProgressVersion
        if (recorded != null && recorded.first === current && recorded.second == playbackChangeVersion) {
            return@LaunchedEffect
        }
        val keys = current.filterNot { it.isDirectory }.map(adapter::mediaKeyFor)
        if (keys.isEmpty()) {
            progressMap = emptyMap()
            loadedProgressVersion = current to playbackChangeVersion
            return@LaunchedEffect
        }
        progressMap = runSuspendCatching {
            PlaybackProgressWriter.default.flush()
            repo.getByMediaKeys(keys)
        }.getOrDefault(progressMap)
        loadedProgressVersion = current to playbackChangeVersion
    }

    // TV 进入搜索覆盖层时自动将 D-Pad 焦点落至顶栏搜索框，下键直达首条结果或停止按钮
    LaunchedEffect(isTv, adapter.searchOverlayActive) {
        if (isTv && adapter.searchOverlayActive) {
            withFrameNanos { }
            runCatching { searchInputFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(isTv, loading, error, currentCrumb.path, entries?.size, adapter.searchOverlayActive) {
        if (loading || adapter.searchOverlayActive) return@LaunchedEffect
        val loadedEntries = entries
        if (!isForwardNavigation && !loadedEntries.isNullOrEmpty()) {
            val savedIdx = savedIndexByPath.remove(currentCrumb.path)
            if (savedIdx != null && savedIdx > 0) {
                val clamped = savedIdx.coerceIn(0, loadedEntries.lastIndex)
                if (isTv) {
                    lastTvFocusedIndex = clamped
                    pendingTvFocusIndex = clamped
                    return@LaunchedEffect
                } else {
                    scrollController.scrollToItem(clamped)
                    return@LaunchedEffect
                }
            }
        }
        if (!isTv) return@LaunchedEffect
        // 等待 LazyColumn 首帧完成 Subcompose 布局后再请求首行焦点，避免未挂载时 requestFocus 被静默吞掉
        withFrameNanos { }
        when {
            error != null -> runCatching { retryFocusRequester.requestFocus() }
            !loadedEntries.isNullOrEmpty() -> {
                if (runCatching { firstEntryFocusRequester.requestFocus() }.isFailure) {
                    withFrameNanos { }
                    runCatching { firstEntryFocusRequester.requestFocus() }
                }
            }
            loadedEntries != null -> runCatching { backFocusRequester.requestFocus() }
        }
    }

    AppBackHandler {
        when {
            showTvJumpDialog -> {
                showTvJumpDialog = false
                pendingTvFocusIndex = lastTvFocusedIndex
            }
            adapter.searchOverlayActive -> adapter.onSearchBack()
            else -> navigator.popOrExit()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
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
                            currentPath = currentCrumb.path,
                            inputFocusRequester = searchInputFocusRequester,
                            downFocusRequester = searchFirstActionFocusRequester,
                        )
                    } else {
                        Breadcrumb(
                            names = effectiveStack.map { it.name },
                            onNavigate = navigator::navigateToIndex,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (adapter.searchOverlayActive) {
                                adapter.onSearchBack()
                            } else {
                                navigator.popOrExit()
                            }
                        },
                        modifier = Modifier.focusRequester(backFocusRequester).tvFocusHighlight(),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.ui_action_back),
                        )
                    }
                },
                actions = {
                    if (!adapter.searchOverlayActive) {
                        IconButton(
                            onClick = {
                                val nextMode = !browserGridMode
                                scope.launch {
                                    settingsRepo.update { it.copy(browser = it.browser.copy(gridMode = nextMode)) }
                                }
                            },
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = if (browserGridMode) Icons.Rounded.ViewList else Icons.Rounded.GridView,
                                contentDescription = stringResource(
                                    if (browserGridMode) R.string.ui_browser_switch_list_cd else R.string.ui_browser_switch_grid_cd,
                                ),
                            )
                        }
                    }
                    if (!adapter.searchOverlayActive && currentPinTarget != null) {
                        val target = currentPinTarget
                        IconButton(
                            onClick = {
                                scope.launch {
                                    runSuspendCatching {
                                        if (isCurrentFolderPinned) {
                                            pinRepo.unpin(target.providerId, target.sourceId, target.folderPath)
                                        } else {
                                            pinRepo.pin(
                                                providerId = target.providerId,
                                                sourceId = target.sourceId,
                                                folderPath = target.folderPath,
                                                displayName = target.displayName,
                                            )
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = if (isCurrentFolderPinned) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                contentDescription = stringResource(
                                    if (isCurrentFolderPinned) {
                                        R.string.ui_browser_unpin_folder_cd
                                    } else {
                                        R.string.ui_browser_pin_folder_cd
                                    },
                                ),
                                tint = if (isCurrentFolderPinned) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                    if (isTv && !adapter.searchOverlayActive && !loading && fastIndex.useAlphabeticIndex) {
                        IconButton(
                            onClick = { showTvJumpDialog = true },
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(
                                Icons.Rounded.SortByAlpha,
                                contentDescription = stringResource(R.string.ui_browser_quick_jump_cd),
                            )
                        }
                    }
                    adapter.TopBarActions(currentCrumb.path)
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.Center,
        ) {
            if (adapter.searchOverlayActive) {
                Box(
                    modifier = if (isTv) {
                        Modifier.fillMaxSize().padding(
                            start = spacing.tvOverscanHorizontal,
                            end = spacing.tvOverscanHorizontal,
                            bottom = spacing.tvOverscanVertical,
                        )
                    } else {
                        Modifier.fillMaxSize()
                    },
                ) {
                    adapter.SearchOverlayBody(
                        source = source,
                        currentPath = currentCrumb.path,
                        navigator = navigator,
                        firstActionFocusRequester = searchFirstActionFocusRequester,
                        onPlay = onPlay,
                    )
                }
            } else {
                when {
                    loading && (!pullRefreshRequested || entries == null) -> UvULoadingPlaceholder()
                    error != null -> Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        UvUErrorPlaceholder(
                            message = error.orEmpty(),
                            onRetry = { retryTrigger++ },
                            retryButtonModifier = Modifier.focusRequester(retryFocusRequester),
                        )
                        if (adapter.openedViaPinnedFolder && currentPinTarget != null && isCurrentFolderPinned) {
                            val staleTarget = currentPinTarget
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        runSuspendCatching {
                                            pinRepo.unpin(
                                                staleTarget.providerId,
                                                staleTarget.sourceId,
                                                staleTarget.folderPath,
                                            )
                                        }
                                        onExit()
                                    }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.ui_browser_remove_stale_pin))
                            }
                        }
                    }
                    else -> Column(Modifier.fillMaxSize()) {
                        val visibleEntries = entries.orEmpty()
                        val folderCount = remember(visibleEntries) { visibleEntries.count { it.isDirectory } }
                        val effectiveGridMode = browserGridMode && folderCount > 0
                        val triggerCoverAndListRefresh: () -> Unit = {
                            val dirKeys = visibleEntries
                                .filter { it.isDirectory }
                                .map { "${adapter.saveKey}|${it.path}" }
                            scope.launch {
                                coverRepo.clearNegativeCacheForKeys(dirKeys)
                                coverRefreshVersion++
                            }
                            retryTrigger++
                        }
                        adapter.HeaderBanner(onRefresh = triggerCoverAndListRefresh)
                        if (visibleEntries.isEmpty()) {
                            UvUEmptyPlaceholder(
                                title = adapter.emptyTitle.ifBlank {
                                    stringResource(R.string.ui_browser_empty_folder)
                                },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        } else {
                            val videoCount = visibleEntries.size - folderCount
                            val summaryText = formatBrowserDirectorySummary(
                                context = uiContext,
                                videoCount = videoCount,
                                folderCount = folderCount,
                            )
                            if (summaryText.isNotEmpty()) {
                                val displaySummary = if (isTv && fastIndex.useAlphabeticIndex) {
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
                                        start = if (isTv) spacing.tvOverscanHorizontal + 4.dp else 20.dp,
                                        end = if (isTv) spacing.tvOverscanHorizontal else 20.dp,
                                        top = 6.dp,
                                        bottom = 4.dp,
                                    ),
                                )
                            }
                            val listContentPadding = if (isTv) {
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
                            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                val onEntryClick: (Int, MediaEntry) -> Unit = { index, entry ->
                                    if (entry.isDirectory) {
                                        // 仅用户显式点击目录时记录父目录焦位/滚动位，避免自动进季覆盖用户位置
                                        savedIndexByPath[currentCrumb.path] = if (isTv) {
                                            index
                                        } else {
                                            scrollController.firstVisibleItemIndex
                                        }
                                        navigator.push(adapter.buildChildCrumb(currentCrumb.path, entry))
                                    } else if (!playing) {
                                        playing = true
                                        coverRepo.cancelActiveProbes()
                                        scope.launch {
                                            try {
                                                runSuspendCatching {
                                                    withContext(Dispatchers.IO) {
                                                        source.resolvePlayMediaWithQueue(entry, visibleEntries)
                                                    }
                                                }.fold(
                                                    onSuccess = onPlay,
                                                    onFailure = {
                                                        error = adapter.playErrorMessage.ifBlank {
                                                            uiContext.localizedStringOrFallback(
                                                                R.string.ui_browser_play_error,
                                                                "Failed to open media. Please refresh and retry",
                                                            )
                                                        }
                                                    },
                                                )
                                            } finally {
                                                playing = false
                                            }
                                        }
                                    }
                                }

                                val tvKeyModifier = if (isTv && fastIndex.showFastNavigation) {
                                    Modifier.onPreviewKeyEvent { keyEvent ->
                                        if (keyEvent.type != KeyEventType.KeyDown || showTvJumpDialog) {
                                            return@onPreviewKeyEvent false
                                        }
                                        when (keyEvent.key) {
                                            Key.Menu -> if (fastIndex.useAlphabeticIndex) {
                                                showTvJumpDialog = true
                                                true
                                            } else {
                                                false
                                            }
                                            Key.DirectionRight -> if (!effectiveGridMode && fastIndex.useAlphabeticIndex) {
                                                showTvJumpDialog = true
                                                true
                                            } else {
                                                false
                                            }
                                            Key.PageDown, Key.ChannelDown -> {
                                                val baseIdx = pendingTvFocusIndex ?: lastTvFocusedIndex
                                                val next = (baseIdx + 10)
                                                    .coerceAtMost(visibleEntries.lastIndex)
                                                pendingTvFocusIndex = next
                                                true
                                            }
                                            Key.PageUp, Key.ChannelUp -> {
                                                val baseIdx = pendingTvFocusIndex ?: lastTvFocusedIndex
                                                val prev = (baseIdx - 10).coerceAtLeast(0)
                                                pendingTvFocusIndex = prev
                                                true
                                            }
                                            else -> false
                                        }
                                    }
                                } else {
                                    Modifier
                                }

                                val renderEntriesContent: @Composable () -> Unit = {
                                    if (browserGridMode) {
                                        LazyVerticalGrid(
                                            columns = GridCells.Adaptive(minSize = if (isTv) 156.dp else 132.dp),
                                            state = gridState,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .then(tvKeyModifier),
                                            contentPadding = listContentPadding,
                                            horizontalArrangement = Arrangement.spacedBy(if (isTv) 14.dp else 10.dp),
                                            verticalArrangement = Arrangement.spacedBy(if (isTv) 14.dp else 10.dp),
                                        ) {
                                            gridItemsIndexed(
                                                items = visibleEntries,
                                                key = { _, it -> "${if (it.isDirectory) "dir" else "file"}:${it.path}" },
                                                span = { _, entry ->
                                                    if (entry.isDirectory) GridItemSpan(1) else GridItemSpan(maxLineSpan)
                                                },
                                            ) { index, entry ->
                                                val itemFocusModifier = when {
                                                    index == pendingTvFocusIndex -> Modifier.focusRequester(jumpTargetFocusRequester)
                                                    index == 0 -> Modifier.focusRequester(firstEntryFocusRequester)
                                                    else -> Modifier
                                                }.then(
                                                    if (isTv) {
                                                        Modifier.onFocusChanged { st ->
                                                            if (st.isFocused) lastTvFocusedIndex = index
                                                        }
                                                    } else {
                                                        Modifier
                                                    },
                                                )
                                                if (entry.isDirectory) {
                                                    val coverKey = "${adapter.saveKey}|${entry.path}"
                                                    FolderCoverCard(
                                                        entry = entry,
                                                        coverKey = coverKey,
                                                        source = source,
                                                        coverRepository = coverRepo,
                                                        refreshVersion = coverRefreshVersion,
                                                        resumeVersion = coverResumeVersion,
                                                        modifier = itemFocusModifier,
                                                        onClick = { onEntryClick(index, entry) },
                                                    )
                                                } else {
                                                    EntryRow(
                                                        entry = entry,
                                                        playbackRecord = progressMap[adapter.mediaKeyFor(entry)],
                                                        modifier = itemFocusModifier,
                                                        onClick = { onEntryClick(index, entry) },
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        LazyColumn(
                                            state = listState,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .then(tvKeyModifier),
                                            contentPadding = listContentPadding,
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            itemsIndexed(
                                                visibleEntries,
                                                key = { _, it -> "${if (it.isDirectory) "dir" else "file"}:${it.path}" },
                                            ) { index, entry ->
                                                val rowFocusModifier = when {
                                                    index == pendingTvFocusIndex -> Modifier.focusRequester(jumpTargetFocusRequester)
                                                    index == 0 -> Modifier.focusRequester(firstEntryFocusRequester)
                                                    else -> Modifier
                                                }.then(
                                                    if (isTv) {
                                                        Modifier.onFocusChanged { st ->
                                                            if (st.isFocused) lastTvFocusedIndex = index
                                                        }
                                                    } else {
                                                        Modifier
                                                    },
                                                )
                                                EntryRow(
                                                    entry = entry,
                                                    playbackRecord = if (entry.isDirectory) null else progressMap[adapter.mediaKeyFor(entry)],
                                                    modifier = rowFocusModifier,
                                                    onClick = { onEntryClick(index, entry) },
                                                )
                                            }
                                        }
                                    }
                                }

                                if (isTv) {
                                    renderEntriesContent()
                                    TvBrowserPositionTrack(
                                        scrollController = scrollController,
                                        totalCount = fastIndex.totalCount,
                                    )
                                } else {
                                    // 仅包裹列表/网格，保持右侧 PhoneBrowserFastNavigator 位于外层 Box 同级上方，防拖拽索引栏误触发下拉刷新
                                    PullToRefreshBox(
                                        isRefreshing = pullRefreshRequested && loading,
                                        onRefresh = {
                                            pullRefreshRequested = true
                                            triggerCoverAndListRefresh()
                                        },
                                        modifier = Modifier.fillMaxSize().clipToBounds(),
                                    ) {
                                        renderEntriesContent()
                                    }
                                    PhoneBrowserFastNavigator(
                                        scrollController = scrollController,
                                        fastIndex = fastIndex,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (isTv && showTvJumpDialog && fastIndex.useAlphabeticIndex) {
                TvAlphabeticJumpDialog(
                    sections = fastIndex.sections,
                    activeSectionIndex = fastIndex.activeSectionIndexFor(lastTvFocusedIndex),
                    onSelect = { section ->
                        showTvJumpDialog = false
                        pendingTvFocusIndex = section.targetIndex
                    },
                    onDismiss = {
                        showTvJumpDialog = false
                        pendingTvFocusIndex = lastTvFocusedIndex
                    },
                )
            }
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
