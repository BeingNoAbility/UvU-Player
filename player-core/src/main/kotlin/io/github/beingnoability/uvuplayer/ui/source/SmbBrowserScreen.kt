package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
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
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.BrowserPrefs
import io.github.beingnoability.uvuplayer.domain.BrowserSearchDefaults
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.browser.BrowserCrumb
import io.github.beingnoability.uvuplayer.ui.browser.BrowserIndexOrder
import io.github.beingnoability.uvuplayer.ui.browser.BrowserNavigator
import io.github.beingnoability.uvuplayer.ui.browser.BrowserSortPresetPicker
import io.github.beingnoability.uvuplayer.ui.browser.MediaBrowserAdapter
import io.github.beingnoability.uvuplayer.ui.browser.PinFolderTarget
import io.github.beingnoability.uvuplayer.ui.browser.RemoteSearchPanel
import io.github.beingnoability.uvuplayer.ui.browser.UnifiedMediaBrowserScreen
import io.github.beingnoability.uvuplayer.ui.browser.browserIndexOrderFor
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.SeasonFolderMatcher
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    settingsRepository: SettingsRepository = SettingsRepositoryProvider.get(LocalContext.current.applicationContext),
    initialPath: String? = null,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val settingsState by settingsRepository.state.collectAsStateWithLifecycle()
    val browser = settingsState.browser
    val source = remember(connection) { SmbSource(connection) }
    var showSortPicker by remember { mutableStateOf(false) }

    LaunchedEffect(settingsRepository) {
        settingsRepository.awaitLoaded()
    }

    val search = rememberSmbSearchController(
        connection = connection,
        source = source,
        browser = browser,
    )

    val normalizedInitialPath = initialPath?.takeIf { it.isNotBlank() }
    val adapter = remember(connection, browser, normalizedInitialPath, context, search) {
        SmbMediaBrowserAdapter(
            connection = connection,
            browser = browser,
            normalizedInitialPath = normalizedInitialPath,
            context = context,
            search = search,
            onOpenSortPicker = { showSortPicker = true },
        )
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
            selectedPreset = browser.sortPreset,
            onSelect = { preset ->
                scope.launch {
                    settingsRepository.update { it.copy(browser = it.browser.copy(sortPreset = preset)) }
                }
            },
            onDismiss = { showSortPicker = false },
            isTv = isTv,
        )
    }
}

@Composable
private fun rememberSmbSearchController(
    connection: SmbConnection,
    source: SmbSource,
    browser: BrowserPrefs,
): SmbSearchController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isSearchModeState = rememberSaveable(connection.id) { mutableStateOf(false) }
    val searchQueryState = rememberSaveable(connection.id) { mutableStateOf("") }
    return remember(connection.id, source, context, scope) {
        SmbSearchController(
            source = source,
            context = context,
            scope = scope,
            isSearchModeState = isSearchModeState,
            searchQueryState = searchQueryState,
        )
    }.also { it.browser = browser }
}

private class SmbSearchController(
    private val source: SmbSource,
    private val context: Context,
    private val scope: CoroutineScope,
    private val isSearchModeState: MutableState<Boolean>,
    private val searchQueryState: MutableState<String>,
) {
    var browser: BrowserPrefs = BrowserPrefs()
    var isSearchMode: Boolean by isSearchModeState
    var searchQuery: String by searchQueryState
    val searchResults = mutableStateListOf<WebDavSearchResult>()
    var isSearching by mutableStateOf(false)
    var searchedCount by mutableIntStateOf(0)
    var maxResultsReached by mutableStateOf(false)
    var stopSearch by mutableStateOf(false)
    var searchError by mutableStateOf<String?>(null)
    private var searchJob: Job? = null

    fun enterSearchMode() {
        isSearchMode = true
        searchResults.clear()
    }

    fun stopActiveSearch() {
        stopSearch = true
        searchJob?.cancel()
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
                val maxResults = BrowserSearchDefaults.DEFAULT_SEARCH_MAX_RESULTS
                runSuspendCatching {
                    source.searchFiles(
                        keyword = kw,
                        startPath = startPath,
                        depthLimit = browser.searchDepthLimit,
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
                }.onFailure {
                    searchError = context.localizedStringOrFallback(
                        R.string.ui_smb_search_failed,
                        "SMB search failed. Check network or share permissions and retry",
                    )
                }
            } finally {
                isSearching = false
            }
        }
    }

    fun playResult(
        mediaSource: MediaSource,
        result: WebDavSearchResult,
        onPlay: (PlayableMedia) -> Unit,
    ) {
        if (result.file.isDirectory) return
        scope.launch {
            runSuspendCatching {
                withContext(Dispatchers.IO) {
                    val parent = resolveSmbSearchNavigatePath(result)
                    val rawSiblings = mediaSource.listFolderAll(parent)
                        .filter { it.isDirectory || isVideoFile(it.name) }
                    val siblings = WebDavFileSorter.sortInBackground(
                        rawSiblings,
                        browser.sortPreset,
                    )
                    mediaSource.resolvePlayMediaWithQueue(result.file, siblings)
                }
            }.fold(
                onSuccess = onPlay,
                onFailure = {
                    searchError = context.localizedStringOrFallback(
                        R.string.ui_smb_play_error_retry,
                        "Failed to open SMB media. Please refresh and retry",
                    )
                },
            )
        }
    }
}

private class SmbMediaBrowserAdapter(
    private val connection: SmbConnection,
    private val browser: BrowserPrefs,
    private val normalizedInitialPath: String?,
    private val context: Context,
    private val search: SmbSearchController,
    private val onOpenSortPicker: () -> Unit,
) : MediaBrowserAdapter {
    override val saveKey: String = "smb:${connection.id}:${normalizedInitialPath.orEmpty()}"
    override val loadKey: Any = Unit
    override val sortKey: Any = browser.sortPreset
    override val indexOrder: BrowserIndexOrder = browserIndexOrderFor(browser.sortPreset)
    override val initialStack: List<BrowserCrumb> =
        smbPathToCrumbs(connection.name, normalizedInitialPath ?: "/")
    override val credentialUnavailable: Boolean get() = connection.credentialUnavailable
    override val credentialUnavailableMessage: String
        get() = context.localizedStringOrFallback(
            R.string.ui_smb_credential_unavailable,
            "SMB credentials unavailable. Please re-enter password",
        )
    override val emptyTitle: String
        get() = context.localizedStringOrFallback(
            R.string.ui_browser_empty_folder,
            "No videos or subfolders in this folder",
        )
    override val playErrorMessage: String
        get() = context.localizedStringOrFallback(
            R.string.ui_smb_play_error,
            "Failed to open SMB media",
        )
    override val searchOverlayActive: Boolean get() = search.isSearchMode
    override val openedViaPinnedFolder: Boolean get() = normalizedInitialPath != null

    override fun pinTargetFor(stack: List<BrowserCrumb>): PinFolderTarget? {
        val leaf = stack.lastOrNull() ?: return null
        return PinFolderTarget(
            providerId = "SMB",
            sourceId = connection.id,
            folderPath = leaf.path,
            displayName = leaf.name,
        )
    }

    override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.smb(connection.id, entry.path)

    override fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
        BrowserCrumb(joinSmbPath(parentPath, entry.name), entry.name)

    override suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
        withContext(Dispatchers.IO) { source.listFolderAll(path) }
            .filter { it.isDirectory || isVideoFile(it.name) }

    override suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> =
        WebDavFileSorter.sortInBackground(rawEntries, browser.sortPreset)

    override fun formatLoadError(error: Throwable): String =
        context.localizedStringOrFallback(
            R.string.ui_smb_load_dir_failed,
            "Failed to read SMB folder. Check network connection or share settings",
        )

    override fun onEntriesLoaded(
        stack: List<BrowserCrumb>,
        entries: List<MediaEntry>,
        isForwardNavigation: Boolean,
        navigator: BrowserNavigator,
    ) {
        if (!isForwardNavigation || !browser.autoEnterSeasonFolder || entries.isEmpty()) return
        val depth = stack.size - 1
        if (depth >= 15) return
        val folders = entries.filter { it.isDirectory }.map { it.name }
        SeasonFolderMatcher.findDefaultMatch(folders)?.let { match ->
            navigator.push(BrowserCrumb(joinSmbPath(stack.last().path, match), match))
        }
    }

    override fun onSearchBack() = search.exitSearchMode()

    @Composable
    override fun TopBarTitleInSearch(
        currentPath: String,
        inputFocusRequester: FocusRequester,
        downFocusRequester: FocusRequester,
    ) {
        TvFriendlyOutlinedTextField(
            value = search.searchQuery,
            onValueChange = { search.searchQuery = it },
            modifier = Modifier.fillMaxWidth().focusRequester(inputFocusRequester),
            placeholder = { Text(stringResource(R.string.ui_browser_search_placeholder)) },
            config = TvTextFieldConfig(
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search.startSearch(currentPath) }),
                downFocusRequester = downFocusRequester,
            ),
        )
    }

    @Composable
    override fun TopBarActions(currentPath: String) {
        if (search.isSearchMode) {
            IconButton(onClick = { search.startSearch(currentPath) }, modifier = Modifier.tvFocusHighlight()) {
                Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.ui_action_search))
            }
        } else {
            IconButton(
                onClick = onOpenSortPicker,
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.Sort,
                    contentDescription = stringResource(R.string.ui_action_sort),
                )
            }
            IconButton(
                onClick = search::enterSearchMode,
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.ui_action_search))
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
            results = search.searchResults,
            isSearching = search.isSearching,
            searchedCount = search.searchedCount,
            maxResultsReached = search.maxResultsReached,
            error = search.searchError,
            onStop = search::stopActiveSearch,
            onRetry = { search.startSearch(currentPath) },
            onNavigate = { result ->
                val targetPath = resolveSmbSearchNavigatePath(result)
                search.exitSearchMode()
                navigator.replaceStack(
                    newStack = smbPathToCrumbs(connection.name, targetPath),
                    isForward = result.file.isDirectory,
                )
            },
            onPlay = { result -> search.playResult(source, result, onPlay) },
            firstActionFocusRequester = firstActionFocusRequester,
            decodeDisplayNames = false,
        )
    }
}

internal fun joinSmbPath(parent: String, child: String): String =
    "/" + listOf(parent.trim('/', '\\'), child.trim('/', '\\')).filter { it.isNotEmpty() }.joinToString("/") + "/"
