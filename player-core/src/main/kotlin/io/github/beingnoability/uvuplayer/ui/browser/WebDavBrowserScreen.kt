package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.components.EpisodeBadge
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.components.formatEpisodeBadge
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.SeasonFolderMatcher
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsState
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStore
import io.github.beingnoability.uvuplayer.webdav.WebDavSource
import io.github.beingnoability.uvuplayer.webdav.stripWebDavBaseMountPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun webDavPathToCrumbs(rootName: String, rawPath: String, baseUrl: String? = null): List<BrowserCrumb> {
    val effectivePath = if (baseUrl.isNullOrBlank()) rawPath else stripWebDavBaseMountPath(baseUrl, rawPath)
    val segments = effectivePath.trim('/').split('/').filter { it.isNotEmpty() }
    val crumbs = ArrayList<BrowserCrumb>(segments.size + 1)
    crumbs.add(BrowserCrumb("/", rootName))
    var acc = ""
    for (seg in segments) {
        acc = "$acc/$seg"
        crumbs.add(BrowserCrumb("$acc/", decodeUrlComponentPreservingPlus(seg)))
    }
    return crumbs
}

internal fun resolveWebDavSearchNavigatePath(baseUrl: String, result: WebDavSearchResult): String {
    val normalized = stripWebDavBaseMountPath(
        baseUrl = baseUrl,
        rawPath = if (result.file.isDirectory) result.file.path else result.fullPath,
    )
    return if (result.file.isDirectory) {
        if (normalized.endsWith("/")) normalized else "$normalized/"
    } else {
        val parent = normalized.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
        if (parent.endsWith("/")) parent else "$parent/"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebDavBrowserScreen(
    onPlay: (PlayableMedia) -> Unit,
    repository: WebDavConnectionRepository,
    settingsStore: WebDavSettingsStore,
    playbackRepository: PlaybackRecordRepository? = null,
    initialConnectionId: String,
    onExit: () -> Unit,
) {
    val settings by settingsStore.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    var selectedConn by remember(initialConnectionId) { mutableStateOf<WebDavConnection?>(null) }
    var connLoading by remember(initialConnectionId) { mutableStateOf(true) }
    var connError by remember(initialConnectionId) { mutableStateOf<String?>(null) }
    var connRetryTrigger by remember(initialConnectionId) { mutableIntStateOf(0) }

    LaunchedEffect(repository, settingsStore, initialConnectionId, connRetryTrigger) {
        connLoading = true
        connError = null
        try {
            settingsStore.awaitLoaded()
            runSuspendCatching { repository.loadAll() }.fold(
                onSuccess = { loaded ->
                    val found = loaded.firstOrNull { it.id == initialConnectionId }
                    if (found == null) onExit() else selectedConn = found
                },
                onFailure = { connError = "连接读取失败，请重试" },
            )
        } finally {
            connLoading = false
        }
    }

    val conn = selectedConn
    if (conn != null) {
        WebDavFileBrowser(
            conn = conn,
            onExit = onExit,
            onPlay = onPlay,
            settings = settings,
            onSelectSortPreset = { preset ->
                scope.launch { settingsStore.update { it.copy(webdavSortPreset = preset) } }
            },
            playbackRepository = playbackRepository,
        )
        return
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text("WebDAV") },
                windowInsets = if (isTv) WindowInsets(0) else TopAppBarDefaults.windowInsets,
                navigationIcon = {
                    IconButton(onClick = onExit, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                connLoading -> UvULoadingPlaceholder()
                connError != null -> UvUErrorPlaceholder(
                    message = connError.orEmpty(),
                    onRetry = { connRetryTrigger++ },
                )
            }
        }
    }
}

@Composable
private fun WebDavFileBrowser(
    conn: WebDavConnection,
    onExit: () -> Unit,
    onPlay: (PlayableMedia) -> Unit,
    settings: WebDavSettingsState,
    onSelectSortPreset: (WebDavSortPreset) -> Unit,
    playbackRepository: PlaybackRecordRepository?,
) {
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val source = remember(conn) { if (conn.credentialUnavailable) null else WebDavSource(conn) }
    var showSortPicker by remember { mutableStateOf(false) }

    var isSearchMode by rememberSaveable(conn.id) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(conn.id) { mutableStateOf("") }
    val searchResults = remember(conn.id) { mutableStateListOf<WebDavSearchResult>() }
    var isSearching by remember(conn.id) { mutableStateOf(false) }
    var searchedCount by remember(conn.id) { mutableIntStateOf(0) }
    var maxResultsReached by remember(conn.id) { mutableStateOf(false) }
    var stopSearch by remember(conn.id) { mutableStateOf(false) }
    var searchError by remember(conn.id) { mutableStateOf<String?>(null) }
    var searchJob by remember(conn.id) { mutableStateOf<Job?>(null) }

    fun exitSearchMode() {
        stopSearch = true
        searchJob?.cancel()
        isSearching = false
        isSearchMode = false
        searchResults.clear()
        searchQuery = ""
    }

    fun startSearch(startPath: String) {
        val webDavSource = source ?: return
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
                runSuspendCatching {
                    withContext(Dispatchers.IO) {
                        webDavSource.searchFiles(
                            keyword = kw,
                            startPath = startPath,
                            scope = settings.webdavSearchScope,
                            depthLimit = settings.webdavSearchDepthLimit,
                            searchTargets = settings.webdavSearchTargets,
                            timeoutSeconds = settings.webdavSearchTimeout.seconds,
                            requestIntervalMs = settings.webdavSearchRequestInterval,
                            onProgress = { s, _ ->
                                scope.launch(Dispatchers.Main) { searchedCount = s }
                            },
                            onResultFound = { r ->
                                if (!stopSearch && !maxReachedFlag.get()) {
                                    val count = foundCount.incrementAndGet()
                                    if (count <= settings.webdavSearchMaxResults) {
                                        val hitLimit = count >= settings.webdavSearchMaxResults &&
                                            maxReachedFlag.compareAndSet(false, true)
                                        scope.launch(Dispatchers.Main) {
                                            if (hitLimit) maxResultsReached = true
                                            if (!stopSearch && searchResults.size < settings.webdavSearchMaxResults) {
                                                searchResults.add(r)
                                            }
                                        }
                                    }
                                }
                            },
                            onStopRequested = { stopSearch || maxReachedFlag.get() },
                        )
                    }
                }.onFailure { searchError = "搜索失败，请重试" }
            } finally {
                isSearching = false
            }
        }
    }

    val adapter = remember(conn, settings) {
        object : MediaBrowserAdapter {
            override val saveKey: String = "webdav:${conn.id}"
            // 排序与网络加载解耦：切换 webdavSortPreset 仅变化 sortKey，零 PROPFIND 原地重排
            override val loadKey: Any = Unit
            override val sortKey: Any = settings.webdavSortPreset
            override val indexOrder: BrowserIndexOrder = when (settings.webdavSortPreset) {
                WebDavSortPreset.DEFAULT -> BrowserIndexOrder.DIRS_FIRST_NAME_ASC
                WebDavSortPreset.NAME_ASC -> BrowserIndexOrder.FLAT_NAME_ASC
                WebDavSortPreset.NAME_DESC -> BrowserIndexOrder.FLAT_NAME_DESC
                WebDavSortPreset.MODIFIED_DESC,
                WebDavSortPreset.MODIFIED_ASC,
                WebDavSortPreset.SIZE_DESC,
                WebDavSortPreset.SIZE_ASC,
                -> BrowserIndexOrder.NON_ALPHABETIC
            }
            override val initialStack: List<BrowserCrumb> =
                webDavPathToCrumbs(conn.name, settings.webdavDefaultDirectory, conn.baseUrl)
            override val showBreadcrumb: Boolean get() = settings.webdavShowBreadcrumb
            override val credentialUnavailable: Boolean get() = conn.credentialUnavailable
            override val credentialUnavailableMessage: String get() = "WebDAV 凭据已失效，请重新添加连接"
            override val searchOverlayActive: Boolean get() = isSearchMode

            override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.webDav(conn.id, entry.path)

            override fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
                BrowserCrumb(
                    path = "${parentPath.trimEnd('/')}/${entry.name}/",
                    name = decodeUrlComponentPreservingPlus(entry.name),
                )

            override suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
                source.listFolder(path)

            override suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> =
                WebDavFileSorter.sortInBackground(rawEntries, settings.webdavSortPreset)

            override fun formatLoadError(error: Throwable): String =
                "加载失败: ${error.message ?: error.toString()}"

            override fun onEntriesLoaded(
                stack: List<BrowserCrumb>,
                entries: List<MediaEntry>,
                isForwardNavigation: Boolean,
                navigator: BrowserNavigator,
            ) {
                // 仅前进导航时自动进入季度子目录，按返回退回父目录时不再重入避免死循环
                if (!isForwardNavigation || !settings.webdavAutoEnterSeasonFolder || entries.isEmpty()) return
                val depth = stack.size - 1
                if (depth >= 15) return
                val folders = entries.filter { it.isDirectory }.map { it.name }
                SeasonFolderMatcher.findMatch(settings.webdavSeasonFolderPattern, folders)?.let { match ->
                    val base = stack.last().path.trimEnd('/')
                    navigator.push(BrowserCrumb("$base/$match/", decodeUrlComponentPreservingPlus(match)))
                }
            }

            override fun onSearchBack() = exitSearchMode()

            @Composable
            override fun TopBarTitleInSearch(currentPath: String) {
                TvFriendlyOutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("搜索文件名") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { startSearch(currentPath) }),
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
                    if (settings.webdavEnableSearch) {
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
            }

            @Composable
            override fun SearchOverlayBody(
                source: MediaSource,
                currentPath: String,
                navigator: BrowserNavigator,
                onPlay: (PlayableMedia) -> Unit,
            ) {
                SearchPanel(
                    results = searchResults,
                    isSearching = isSearching,
                    searchedCount = searchedCount,
                    maxResultsReached = maxResultsReached,
                    error = searchError,
                    onStop = { stopSearch = true },
                    onRetry = { startSearch(currentPath) },
                    onNavigate = { result ->
                        val targetPath = resolveWebDavSearchNavigatePath(conn.baseUrl, result)
                        exitSearchMode()
                        navigator.replaceStack(
                            newStack = webDavPathToCrumbs(conn.name, targetPath),
                            isForward = result.file.isDirectory,
                        )
                    },
                    onPlay = { result ->
                        if (!result.file.isDirectory) {
                            scope.launch {
                                runSuspendCatching {
                                    withContext(Dispatchers.IO) {
                                        val parent = resolveWebDavSearchNavigatePath(conn.baseUrl, result)
                                        val siblings = WebDavFileSorter.sortInBackground(
                                            source.listFolder(parent),
                                            settings.webdavSortPreset,
                                        )
                                        source.resolvePlayMediaWithQueue(result.file, siblings)
                                    }
                                }.fold(
                                    onSuccess = onPlay,
                                    onFailure = { searchError = "媒体打开失败，请刷新后重试" },
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    UnifiedMediaBrowserScreen(
        source = source ?: UnusedCredentialMediaSource,
        adapter = adapter,
        playbackRepository = playbackRepository,
        onPlay = onPlay,
        onExit = onExit,
    )

    if (showSortPicker) {
        val sortOptions = remember {
            WebDavSortPreset.entries.map { preset ->
                UvUPickerOption(
                    value = preset,
                    label = preset.displayName,
                    subtitle = preset.description,
                )
            }
        }
        UvUOptionPickerSheetOrDialog(
            title = "排序方式",
            options = sortOptions,
            selectedValue = settings.webdavSortPreset,
            onSelect = onSelectSortPreset,
            onDismiss = { showSortPicker = false },
            isTv = isTv,
        )
    }
}

private object UnusedCredentialMediaSource : MediaSource {
    override val kind = io.github.beingnoability.uvuplayer.core.media.MediaSourceKind.WEBDAV
    override val displayName: String = ""
    override suspend fun listFolder(path: String): List<MediaEntry> = emptyList()
    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia = error("credential unavailable")
    override suspend fun testConnection(): Boolean = false
    override fun close() = Unit
}

@Composable
private fun SearchPanel(
    results: List<WebDavSearchResult>,
    isSearching: Boolean,
    searchedCount: Int,
    maxResultsReached: Boolean,
    error: String?,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onNavigate: (WebDavSearchResult) -> Unit,
    onPlay: (WebDavSearchResult) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                when {
                    isSearching -> "搜索中... 已扫 $searchedCount 项, 找到 ${results.size} 个"
                    results.isEmpty() -> "未找到结果"
                    else -> "找到 ${results.size} 个结果" + if (maxResultsReached) "(已达上限)" else ""
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isSearching) TextButton(onClick = onStop, modifier = Modifier.tvFocusHighlight()) { Text("停止") }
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
                TextButton(onClick = onRetry, modifier = Modifier.tvFocusHighlight()) { Text("重试") }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(results, key = { it.relativePath }) { result ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = UvUShapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (result.file.isDirectory) Icons.Filled.Folder else Icons.Filled.Movie,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            val displayName = remember(result.file.name, result.file.isDirectory) {
                                if (result.file.isDirectory) {
                                    decodeUrlComponentPreservingPlus(result.file.name)
                                } else {
                                    cleanMediaDisplayTitle(result.file.name)
                                }
                            }
                            val displayRelativePath = remember(result.relativePath) {
                                decodeUrlComponentPreservingPlus(result.relativePath)
                            }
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
                        TextButton(onClick = { onNavigate(result) }, modifier = Modifier.tvFocusHighlight()) { Text("跳转") }
                        if (!result.file.isDirectory) {
                            TextButton(onClick = { onPlay(result) }, modifier = Modifier.tvFocusHighlight()) { Text("播放") }
                        }
                    }
                }
            }
        }
    }
}
