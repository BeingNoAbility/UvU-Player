package io.github.beingnoability.uvuplayer.ui.source

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.browser.BrowserCrumb
import io.github.beingnoability.uvuplayer.ui.browser.BrowserIndexOrder
import io.github.beingnoability.uvuplayer.ui.browser.BrowserNavigator
import io.github.beingnoability.uvuplayer.ui.browser.BrowserSortPresetPicker
import io.github.beingnoability.uvuplayer.ui.browser.MediaBrowserAdapter
import io.github.beingnoability.uvuplayer.ui.browser.RemoteSearchPanel
import io.github.beingnoability.uvuplayer.ui.browser.UnifiedMediaBrowserScreen
import io.github.beingnoability.uvuplayer.ui.browser.browserIndexOrderFor
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.SeasonFolderMatcher
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStore
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStoreProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun filterAndSortSmbEntries(raw: List<MediaEntry>): List<MediaEntry> =
    NaturalMediaNameComparator.sortEntriesDirectoriesFirst(
        raw.filter { it.isDirectory || isVideoFile(it.name) },
    )

internal fun smbPathToCrumbs(rootName: String, rawPath: String): List<BrowserCrumb> {
    val segments = rawPath.trim('/', '\\').split('/', '\\').filter { it.isNotEmpty() }
    val crumbs = ArrayList<BrowserCrumb>(segments.size + 1)
    crumbs.add(BrowserCrumb("/", rootName))
    var acc = ""
    for (seg in segments) {
        acc = "$acc/$seg"
        crumbs.add(BrowserCrumb("$acc/", seg))
    }
    return crumbs
}

internal fun resolveSmbSearchNavigatePath(result: WebDavSearchResult): String {
    val clean = result.file.path.replace('\\', '/').trim('/')
    if (clean.isEmpty()) return "/"
    return if (result.file.isDirectory) {
        "/$clean/"
    } else {
        val parent = clean.substringBeforeLast('/', "")
        if (parent.isEmpty()) "/" else "/$parent/"
    }
}

@Composable
fun SmbBrowserScreen(
    onPlay: (PlayableMedia) -> Unit,
    connection: SmbConnection,
    playbackRepository: PlaybackRecordRepository? = null,
    settingsStore: WebDavSettingsStore = WebDavSettingsStoreProvider.get(LocalContext.current.applicationContext),
    onExit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val settings by settingsStore.state.collectAsStateWithLifecycle()
    val source = remember(connection) { SmbSource(connection) }
    var showSortPicker by remember { mutableStateOf(false) }

    var isSearchMode by rememberSaveable(connection.id) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(connection.id) { mutableStateOf("") }
    val searchResults = remember(connection.id) { mutableStateListOf<WebDavSearchResult>() }
    var isSearching by remember(connection.id) { mutableStateOf(false) }
    var searchedCount by remember(connection.id) { mutableIntStateOf(0) }
    var maxResultsReached by remember(connection.id) { mutableStateOf(false) }
    var stopSearch by remember(connection.id) { mutableStateOf(false) }
    var searchError by remember(connection.id) { mutableStateOf<String?>(null) }
    var searchJob by remember(connection.id) { mutableStateOf<Job?>(null) }

    LaunchedEffect(settingsStore) {
        settingsStore.awaitLoaded()
    }

    fun exitSearchMode() {
        stopSearch = true
        searchJob?.cancel()
        isSearching = false
        isSearchMode = false
        searchResults.clear()
        searchQuery = ""
    }

    fun startSearch(startPath: String) {
        val kw = searchQuery.trim()
        if (kw.isBlank()) return
        searchResults.clear()
        searchedCount = 0
        maxResultsReached = false
        stopSearch = false
        searchError = null
        isSearching = true
        searchJob?.cancel()
        searchJob = scope.launch {
            try {
                val foundCount = AtomicInteger(0)
                val maxReachedFlag = AtomicBoolean(false)
                val maxResults = WebDavSettingsStore.DEFAULT_SEARCH_MAX_RESULTS
                runSuspendCatching {
                    source.searchFiles(
                        keyword = kw,
                        startPath = startPath,
                        depthLimit = settings.webdavSearchDepthLimit,
                        maxResults = maxResults,
                        onProgress = { s, _ ->
                            scope.launch(Dispatchers.Main) { searchedCount = s }
                        },
                        onResultFound = { r ->
                            if (!stopSearch && !maxReachedFlag.get()) {
                                val count = foundCount.incrementAndGet()
                                if (count <= maxResults) {
                                    val hitLimit = count >= maxResults &&
                                        maxReachedFlag.compareAndSet(false, true)
                                    scope.launch(Dispatchers.Main) {
                                        if (hitLimit) maxResultsReached = true
                                        if (!stopSearch && searchResults.size < maxResults) {
                                            searchResults.add(r)
                                        }
                                    }
                                }
                            }
                        },
                        onStopRequested = { stopSearch || maxReachedFlag.get() },
                    )
                }.onFailure { searchError = "SMB 搜索失败，请检查网络或共享权限后重试" }
            } finally {
                isSearching = false
            }
        }
    }

    val adapter = remember(connection, settings) {
        object : MediaBrowserAdapter {
            override val saveKey: String = "smb:${connection.id}"
            override val loadKey: Any = Unit
            override val sortKey: Any = settings.webdavSortPreset
            override val indexOrder: BrowserIndexOrder = browserIndexOrderFor(settings.webdavSortPreset)
            override val initialStack: List<BrowserCrumb> = listOf(BrowserCrumb("/", connection.name))
            override val credentialUnavailable: Boolean get() = connection.credentialUnavailable
            override val credentialUnavailableMessage: String = "SMB 凭据不可用，请重新输入密码"
            override val emptyTitle: String = "该目录没有视频或子目录"
            override val playErrorMessage: String = "SMB 媒体打开失败"
            override val searchOverlayActive: Boolean get() = isSearchMode

            override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.smb(connection.id, entry.path)

            override fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
                BrowserCrumb(joinSmbPath(parentPath, entry.name), entry.name)

            override suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
                withContext(Dispatchers.IO) { source.listFolderAll(path) }
                    .filter { it.isDirectory || isVideoFile(it.name) }

            override suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> =
                WebDavFileSorter.sortInBackground(rawEntries, settings.webdavSortPreset)

            override fun formatLoadError(error: Throwable): String =
                "SMB 目录读取失败，请检查网络连接或共享配置"

            override fun onEntriesLoaded(
                stack: List<BrowserCrumb>,
                entries: List<MediaEntry>,
                isForwardNavigation: Boolean,
                navigator: BrowserNavigator,
            ) {
                if (!isForwardNavigation || !settings.webdavAutoEnterSeasonFolder || entries.isEmpty()) return
                val depth = stack.size - 1
                if (depth >= 15) return
                val folders = entries.filter { it.isDirectory }.map { it.name }
                SeasonFolderMatcher.findDefaultMatch(folders)?.let { match ->
                    navigator.push(BrowserCrumb(joinSmbPath(stack.last().path, match), match))
                }
            }

            override fun onSearchBack() = exitSearchMode()

            @Composable
            override fun TopBarTitleInSearch(
                currentPath: String,
                inputFocusRequester: FocusRequester,
                downFocusRequester: FocusRequester,
            ) {
                TvFriendlyOutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(inputFocusRequester),
                    singleLine = true,
                    placeholder = { Text("搜索文件名") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { startSearch(currentPath) }),
                    downFocusRequester = downFocusRequester,
                )
            }

            @Composable
            override fun TopBarActions(currentPath: String) {
                if (isSearchMode) {
                    IconButton(onClick = { startSearch(currentPath) }, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Search, contentDescription = "搜索")
                    }
                } else {
                    IconButton(
                        onClick = { showSortPicker = true },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Sort, contentDescription = "排序")
                    }
                    IconButton(
                        onClick = {
                            isSearchMode = true
                            searchResults.clear()
                        },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Icon(Icons.Filled.Search, contentDescription = "搜索")
                    }
                }
            }

            @Composable
            override fun SearchOverlayBody(
                source: MediaSource,
                currentPath: String,
                navigator: BrowserNavigator,
                firstActionFocusRequester: FocusRequester,
                onPlay: (PlayableMedia) -> Unit,
            ) {
                RemoteSearchPanel(
                    results = searchResults,
                    isSearching = isSearching,
                    searchedCount = searchedCount,
                    maxResultsReached = maxResultsReached,
                    error = searchError,
                    onStop = {
                        stopSearch = true
                        searchJob?.cancel()
                    },
                    onRetry = { startSearch(currentPath) },
                    onNavigate = { result ->
                        val targetPath = resolveSmbSearchNavigatePath(result)
                        exitSearchMode()
                        navigator.replaceStack(
                            newStack = smbPathToCrumbs(connection.name, targetPath),
                            isForward = result.file.isDirectory,
                        )
                    },
                    onPlay = { result ->
                        if (!result.file.isDirectory) {
                            scope.launch {
                                runSuspendCatching {
                                    withContext(Dispatchers.IO) {
                                        val parent = resolveSmbSearchNavigatePath(result)
                                        val rawSiblings = source.listFolderAll(parent)
                                            .filter { it.isDirectory || isVideoFile(it.name) }
                                        val siblings = WebDavFileSorter.sortInBackground(
                                            rawSiblings,
                                            settings.webdavSortPreset,
                                        )
                                        source.resolvePlayMediaWithQueue(result.file, siblings)
                                    }
                                }.fold(
                                    onSuccess = onPlay,
                                    onFailure = { searchError = "SMB 媒体打开失败，请刷新后重试" },
                                )
                            }
                        }
                    },
                    firstActionFocusRequester = firstActionFocusRequester,
                    decodeDisplayNames = false,
                )
            }
        }
    }

    UnifiedMediaBrowserScreen(
        source = source,
        adapter = adapter,
        playbackRepository = playbackRepository,
        onPlay = onPlay,
        onExit = onExit,
    )

    if (showSortPicker) {
        BrowserSortPresetPicker(
            selectedPreset = settings.webdavSortPreset,
            onSelect = { preset ->
                scope.launch { settingsStore.update { it.copy(webdavSortPreset = preset) } }
            },
            onDismiss = { showSortPicker = false },
            isTv = isTv,
        )
    }
}

internal fun joinSmbPath(parent: String, child: String): String =
    "/" + listOf(parent.trim('/', '\\'), child.trim('/', '\\')).filter { it.isNotEmpty() }.joinToString("/") + "/"
