package io.github.beingnoability.uvuplayer.ui.local

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.local.LocalDirectory
import io.github.beingnoability.uvuplayer.local.LocalDirectoryRepository
import io.github.beingnoability.uvuplayer.local.LocalSource
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.browser.BrowserCrumb
import io.github.beingnoability.uvuplayer.ui.browser.BrowserIndexOrder
import io.github.beingnoability.uvuplayer.ui.browser.BrowserSortPresetPicker
import io.github.beingnoability.uvuplayer.ui.browser.MediaBrowserAdapter
import io.github.beingnoability.uvuplayer.ui.browser.UnifiedMediaBrowserScreen
import io.github.beingnoability.uvuplayer.ui.browser.browserIndexOrderFor
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStore
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStoreProvider
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalBrowserScreen(
    onPlay: (PlayableMedia) -> Unit,
    repository: LocalDirectoryRepository,
    playbackRepository: PlaybackRecordRepository? = null,
    initialUri: String,
    settingsStore: WebDavSettingsStore = WebDavSettingsStoreProvider.get(LocalContext.current.applicationContext),
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val settings by settingsStore.state.collectAsStateWithLifecycle()
    var showSortPicker by remember { mutableStateOf(false) }
    var selectedDir by remember(initialUri) { mutableStateOf<LocalDirectory?>(null) }
    var dirLoading by remember(initialUri) { mutableStateOf(true) }
    var dirError by remember(initialUri) { mutableStateOf<String?>(null) }
    var dirRetryTrigger by remember(initialUri) { mutableIntStateOf(0) }

    LaunchedEffect(repository, settingsStore, initialUri, dirRetryTrigger) {
        dirLoading = true
        dirError = null
        try {
            settingsStore.awaitLoaded()
            runSuspendCatching { repository.loadAll() }.fold(
                onSuccess = { loaded ->
                    val found = loaded.firstOrNull { it.uri == initialUri }
                    if (found == null) onExit() else selectedDir = found
                },
                onFailure = { dirError = "目录读取失败，请重试" },
            )
        } finally {
            dirLoading = false
        }
    }

    val dir = selectedDir
    if (dir != null) {
        val source = remember(context, dir.uri, dir.name) {
            LocalSource(context, Uri.parse(dir.uri), dir.name)
        }
        val isDirectPath = remember(dir.uri) {
            dir.uri.startsWith("file://", ignoreCase = true) || dir.uri.startsWith("/")
        }
        val adapter = remember(dir, isDirectPath, settings) {
            object : MediaBrowserAdapter {
                override val saveKey: String = "local:${dir.uri}"
                override val sortKey: Any = settings.webdavSortPreset
                override val indexOrder: BrowserIndexOrder = browserIndexOrderFor(settings.webdavSortPreset)
                override val initialStack: List<BrowserCrumb> = listOf(BrowserCrumb(dir.uri, dir.name))
                override val emptyTitle: String = "该目录没有视频或子目录"
                override val playErrorMessage: String = "打开本地视频失败"

                override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.local(entry.path)

                override suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> =
                    WebDavFileSorter.sortInBackground(rawEntries, settings.webdavSortPreset)

                override fun formatLoadError(error: Throwable): String =
                    error.message ?: "读取本地目录失败"

                @Composable
                override fun TopBarActions(currentPath: String) {
                    IconButton(
                        onClick = { showSortPicker = true },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Sort, contentDescription = "排序")
                    }
                }

                @Composable
                override fun HeaderBanner(onRefresh: () -> Unit) {
                    if (!isDirectPath) return
                    var hasDirectPerm by remember(dir.uri) { mutableStateOf(hasStorageReadPermission(context)) }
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
                                "缺少本地视频读取权限，部分文件可能无法显示",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = { permLauncher.launch(requiredStoragePermissionName()) },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text("授予权限")
                            }
                        }
                        HorizontalDivider()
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
                selectedPreset = settings.webdavSortPreset,
                onSelect = { preset ->
                    scope.launch { settingsStore.update { it.copy(webdavSortPreset = preset) } }
                },
                onDismiss = { showSortPicker = false },
                isTv = isTv,
            )
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("本地文件") },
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
                dirLoading -> UvULoadingPlaceholder()
                dirError != null -> UvUErrorPlaceholder(
                    message = dirError.orEmpty(),
                    onRetry = { dirRetryTrigger++ },
                )
            }
        }
    }
}
