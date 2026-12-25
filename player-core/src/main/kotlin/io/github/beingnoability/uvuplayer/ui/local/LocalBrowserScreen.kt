package io.github.beingnoability.uvuplayer.ui.local

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.local.LocalDirectory
import io.github.beingnoability.uvuplayer.local.LocalDirectoryRepository
import io.github.beingnoability.uvuplayer.local.LocalSource
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.browser.BrowserCrumb
import io.github.beingnoability.uvuplayer.ui.browser.BrowserIndexOrder
import io.github.beingnoability.uvuplayer.ui.browser.BrowserSortPresetPicker
import io.github.beingnoability.uvuplayer.ui.browser.MediaBrowserAdapter
import io.github.beingnoability.uvuplayer.ui.browser.PinFolderTarget
import io.github.beingnoability.uvuplayer.ui.browser.UnifiedMediaBrowserScreen
import io.github.beingnoability.uvuplayer.ui.browser.browserIndexOrderFor
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import kotlinx.coroutines.launch

internal fun localPathToCrumbs(rootUri: String, rootName: String, initialPath: String?): List<BrowserCrumb> {
    val rootCrumb = BrowserCrumb(rootUri, rootName)
    val target = initialPath?.takeIf { it.isNotBlank() && it != rootUri } ?: return listOf(rootCrumb)
    if (rootUri.startsWith("/") && target.startsWith(rootUri.trimEnd('/') + "/")) {
        val rel = target.removePrefix(rootUri.trimEnd('/') + "/").trim('/')
        val segments = rel.split('/').filter { it.isNotEmpty() }
        val crumbs = ArrayList<BrowserCrumb>(segments.size + 1)
        crumbs.add(rootCrumb)
        var acc = rootUri.trimEnd('/')
        for (seg in segments) {
            acc = "$acc/$seg"
            crumbs.add(BrowserCrumb(acc, seg))
        }
        return crumbs
    }
    val leafName = decodeUrlComponentPreservingPlus(target.trimEnd('/').substringAfterLast('/').substringAfterLast(':'))
        .ifBlank { rootName }
    return listOf(rootCrumb, BrowserCrumb(target, leafName))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalBrowserScreen(
    onPlay: (PlayableMedia) -> Unit,
    repository: LocalDirectoryRepository,
    playbackRepository: PlaybackRecordRepository? = null,
    initialUri: String,
    initialPath: String? = null,
    settingsRepository: SettingsRepository = SettingsRepositoryProvider.get(LocalContext.current.applicationContext),
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val settingsState by settingsRepository.state.collectAsStateWithLifecycle()
    val browser = settingsState.browser
    var showSortPicker by remember { mutableStateOf(false) }
    var selectedDir by remember(initialUri) { mutableStateOf<LocalDirectory?>(null) }
    var dirLoading by remember(initialUri) { mutableStateOf(true) }
    var dirError by remember(initialUri) { mutableStateOf<String?>(null) }
    var dirRetryTrigger by remember(initialUri) { mutableIntStateOf(0) }

    LaunchedEffect(repository, settingsRepository, initialUri, dirRetryTrigger) {
        dirLoading = true
        dirError = null
        try {
            settingsRepository.awaitLoaded()
            runSuspendCatching { repository.loadAll() }.fold(
                onSuccess = { loaded ->
                    val found = loaded.firstOrNull { it.uri == initialUri }
                    if (found == null) onExit() else selectedDir = found
                },
                onFailure = {
                    dirError = context.localizedStringOrFallback(
                        R.string.ui_local_load_dir_failed,
                        "Failed to load folder. Please retry",
                    )
                },
            )
        } finally {
            dirLoading = false
        }
    }

    val dir = selectedDir
    if (dir != null) {
        val source = remember(context, dir.uri, dir.name) {
            LocalSource(context, dir.uri.toUri(), dir.name)
        }
        val isDirectPath = remember(dir.uri) {
            dir.uri.startsWith("file://", ignoreCase = true) || dir.uri.startsWith("/")
        }
        val normalizedInitialPath = initialPath?.takeIf { it.isNotBlank() }
        val adapter = remember(dir, isDirectPath, browser, normalizedInitialPath, context) {
            object : MediaBrowserAdapter {
                override val saveKey: String = "local:${dir.uri}:${normalizedInitialPath.orEmpty()}"
                override val sortKey: Any = browser.sortPreset
                override val indexOrder: BrowserIndexOrder = browserIndexOrderFor(browser.sortPreset)
                override val initialStack: List<BrowserCrumb> =
                    localPathToCrumbs(dir.uri, dir.name, normalizedInitialPath)
                override val emptyTitle: String
                    get() = context.localizedStringOrFallback(
                        R.string.ui_browser_empty_folder,
                        "No videos or subfolders in this folder",
                    )
                override val playErrorMessage: String
                    get() = context.localizedStringOrFallback(
                        R.string.ui_local_play_error,
                        "Failed to open local video",
                    )
                override val openedViaPinnedFolder: Boolean get() = normalizedInitialPath != null

                override fun pinTargetFor(stack: List<BrowserCrumb>): PinFolderTarget? {
                    val leaf = stack.lastOrNull() ?: return null
                    return PinFolderTarget(
                        providerId = "LOCAL",
                        sourceId = dir.uri,
                        folderPath = leaf.path,
                        displayName = leaf.name,
                    )
                }

                override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.local(entry.path)

                override suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> =
                    WebDavFileSorter.sortInBackground(rawEntries, browser.sortPreset)

                override fun formatLoadError(error: Throwable): String =
                    error.message ?: context.localizedStringOrFallback(
                        R.string.ui_local_read_dir_failed,
                        "Failed to read local folder",
                    )

                @Composable
                override fun TopBarActions(currentPath: String) {
                    IconButton(
                        onClick = { showSortPicker = true },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Sort,
                            contentDescription = stringResource(R.string.ui_action_sort),
                        )
                    }
                }

                @Composable
                override fun HeaderBanner(onRefresh: () -> Unit) {
                    if (isDirectPath) {
                        LocalDirectPathPermissionBanner(dirUri = dir.uri, onRefresh = onRefresh)
                    }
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
        return
    }

    LocalDirectoryPlaceholderScaffold(
        dirLoading = dirLoading,
        dirError = dirError,
        onRetry = { dirRetryTrigger++ },
        onExit = onExit,
    )
}

@Composable
private fun LocalDirectPathPermissionBanner(
    dirUri: String,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val permDeclared = remember(context) { isStorageReadPermissionDeclared(context) }
    if (!permDeclared) return
    var hasDirectPerm by remember(dirUri) { mutableStateOf(hasStorageReadPermission(context)) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasDirectPerm = granted
        if (granted) onRefresh()
    }
    if (!hasDirectPerm) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.ui_local_missing_permission_banner),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = { permLauncher.launch(requiredStoragePermissionName()) },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text(stringResource(R.string.ui_local_grant_permission))
            }
        }
        HorizontalDivider()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalDirectoryPlaceholderScaffold(
    dirLoading: Boolean,
    dirError: String?,
    onRetry: () -> Unit,
    onExit: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ui_local_files_title)) },
                navigationIcon = {
                    IconButton(onClick = onExit, modifier = Modifier.tvFocusHighlight()) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.ui_action_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                dirLoading -> UvULoadingPlaceholder()
                dirError != null -> UvUErrorPlaceholder(
                    message = dirError,
                    onRetry = onRetry,
                )
            }
        }
    }
}
