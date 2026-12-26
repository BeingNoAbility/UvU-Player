package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.playback.FolderKeyResolver
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PinnedFolder
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepository
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class MediaSourceUiState(
    val items: List<MediaSourceEntryItem> = emptyList(),
    val pinnedFolders: List<PinnedFolder> = emptyList(),
    val loading: Boolean = true,
    val loadError: String? = null,
    @param:StringRes val loadErrorRes: Int? = null,
    val mutationInProgress: Boolean = false,
)

/**
 * 媒体源列表 ViewModel：
 * - 跨路由（`HomeRoute` <-> `MediaBrowserRoute`）保持已加载的 [items]，
 *   返回首页时不会重新展示全屏 Loading 卸载 `LazyColumn`，稳定保留列表滚动位置；
 * - 使用 [sourceOperationMutex] 串行化增删变更，避免并发修改竞态。
 */
class MediaSourceViewModel(
    private val loadProvidersItems: suspend (List<MediaSourceProvider>) -> List<MediaSourceEntryItem>,
    private val removeProviderItem: suspend (MediaSourceProvider, String) -> Unit,
    private val pinnedFolderRepo: PinnedFolderRepository? = null,
    private val folderPrefsRepo: FolderPlaybackPrefsRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scopeOverride: CoroutineScope? = null,
) : ViewModel() {

    private val coroutineScope: CoroutineScope
        get() = scopeOverride ?: viewModelScope

    private val sourceOperationMutex = Mutex()
    private val _uiState = MutableStateFlow(MediaSourceUiState())
    val uiState: StateFlow<MediaSourceUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var lastLoadedProviderIds: List<String>? = null
    private var hasLoadedOnce: Boolean = false

    init {
        if (pinnedFolderRepo != null) {
            coroutineScope.launch {
                pinnedFolderRepo.changeVersion.collect {
                    refreshPinnedFolders()
                }
            }
        }
    }

    fun refreshPinnedFolders() {
        val repo = pinnedFolderRepo ?: return
        coroutineScope.launch {
            runSuspendCatching {
                withContext(ioDispatcher) { repo.listAll() }
            }.onSuccess { pins ->
                _uiState.update { it.copy(pinnedFolders = pins) }
            }
        }
    }

    fun unpinFolder(folder: PinnedFolder) {
        val repo = pinnedFolderRepo ?: return
        coroutineScope.launch {
            runSuspendCatching {
                withContext(ioDispatcher) {
                    repo.unpin(folder.providerId, folder.sourceId, folder.folderPath)
                }
            }
        }
    }

    fun onProvidersVisible(providers: List<MediaSourceProvider>) {
        val ids = providers.map { it.providerId }
        val providersChanged = lastLoadedProviderIds != ids
        val hasError = _uiState.value.loadError != null || _uiState.value.loadErrorRes != null
        if (!hasLoadedOnce || providersChanged || hasError) {
            refresh(providers, force = false)
        } else {
            // 已有缓存列表时后台静默同步，不进入全屏 loading 态，确保 LazyColumn 保持挂载与滚动位置
            refresh(providers, force = false, silent = true)
        }
    }

    fun refresh(
        providers: List<MediaSourceProvider>,
        force: Boolean = true,
        silent: Boolean = false,
    ) {
        refreshJob?.cancel()
        val ids = providers.map { it.providerId }
        val shouldShowFullScreenLoading = !silent && _uiState.value.items.isEmpty()
        _uiState.update { current ->
            current.copy(
                loading = if (shouldShowFullScreenLoading) true else current.loading && current.items.isEmpty(),
                loadError = if (force || current.items.isEmpty()) null else current.loadError,
                loadErrorRes = if (force || current.items.isEmpty()) null else current.loadErrorRes,
            )
        }
        refreshJob = coroutineScope.launch {
            runSuspendCatching {
                sourceOperationMutex.withLock {
                    withContext(ioDispatcher) {
                        val loaded = loadProvidersItems(providers)
                        val pins = pinnedFolderRepo?.let { runSuspendCatching { it.listAll() }.getOrDefault(emptyList()) }
                            ?: _uiState.value.pinnedFolders
                        loaded to pins
                    }
                }
            }.fold(
                onSuccess = { (loaded, pins) ->
                    hasLoadedOnce = true
                    lastLoadedProviderIds = ids
                    _uiState.update { current ->
                        current.copy(
                            items = loaded,
                            pinnedFolders = pins,
                            loading = false,
                            loadError = null,
                            loadErrorRes = null,
                        )
                    }
                },
                onFailure = {
                    _uiState.update { current ->
                        val shouldShowError = current.items.isEmpty() || force
                        current.copy(
                            loading = false,
                            loadError = if (shouldShowError) null else current.loadError,
                            loadErrorRes = if (shouldShowError) R.string.ui_source_load_failed else current.loadErrorRes,
                        )
                    }
                },
            )
        }
    }

    fun removeItem(
        provider: MediaSourceProvider,
        itemId: String,
        managedProviders: List<MediaSourceProvider>,
    ) {
        if (_uiState.value.mutationInProgress) return
        refreshJob?.cancel()
        _uiState.update { it.copy(mutationInProgress = true, loadError = null, loadErrorRes = null) }
        coroutineScope.launch {
            try {
                sourceOperationMutex.withLock {
                    runSuspendCatching {
                        withContext(ioDispatcher) {
                            removeProviderItem(provider, itemId)
                            // 删除父媒体源时级联清除归属该源的全部收藏目录与目录播放偏好
                            pinnedFolderRepo?.let { repo ->
                                runSuspendCatching { repo.deleteBySource(provider.providerId, itemId) }
                            }
                            folderPrefsRepo?.let { repo ->
                                val prefix = when (provider.providerId) {
                                    "WEBDAV" -> FolderKeyResolver.webDavPrefix(itemId)
                                    "SMB" -> FolderKeyResolver.smbPrefix(itemId)
                                    "LOCAL" -> FolderKeyResolver.localPrefixForSourceId(itemId)
                                    else -> null
                                }
                                if (prefix != null) {
                                    runSuspendCatching {
                                        if (prefix.startsWith("local:path:")) {
                                            // 直连本地路径无尾斜杠，精确删本目录 + 尾斜杠前缀删子目录，避免误清 /Movies2 等同名兄弟目录
                                            repo.delete(prefix)
                                            repo.deleteByPrefix("$prefix/")
                                        } else {
                                            repo.deleteByPrefix(prefix)
                                        }
                                    }
                                }
                            }
                        }
                    }.onSuccess {
                        val reloaded = runSuspendCatching {
                            withContext(ioDispatcher) {
                                val loaded = loadProvidersItems(managedProviders)
                                val pins = pinnedFolderRepo?.let { runSuspendCatching { it.listAll() }.getOrDefault(emptyList()) }
                                    ?: _uiState.value.pinnedFolders
                                loaded to pins
                            }
                        }
                        reloaded.fold(
                            onSuccess = { (loaded, pins) ->
                                hasLoadedOnce = true
                                lastLoadedProviderIds = managedProviders.map { it.providerId }
                                _uiState.update { current ->
                                    current.copy(
                                        items = loaded,
                                        pinnedFolders = pins,
                                        loading = false,
                                        loadError = null,
                                        loadErrorRes = null,
                                    )
                                }
                            },
                            onFailure = {
                                _uiState.update { current ->
                                    current.copy(loadError = null, loadErrorRes = R.string.ui_source_load_failed)
                                }
                            },
                        )
                    }.onFailure {
                        _uiState.update { current ->
                            current.copy(loadError = null, loadErrorRes = R.string.ui_source_remove_failed)
                        }
                    }
                }
            } finally {
                _uiState.update { it.copy(mutationInProgress = false) }
            }
        }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(loadError = message, loadErrorRes = null) }
    }
}

class MediaSourceViewModelFactory(
    appContext: Context,
) : ViewModelProvider.Factory {
    private val context = appContext.applicationContext

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(MediaSourceViewModel::class.java)) {
            "Unsupported ViewModel class: ${modelClass.name}"
        }
        return MediaSourceViewModel(
            loadProvidersItems = { providers ->
                providers.flatMap { provider -> provider.loadItems(context) }
            },
            removeProviderItem = { provider, itemId ->
                provider.removeItem(context, itemId)
            },
            pinnedFolderRepo = PinnedFolderRepositoryImpl.get(context),
            folderPrefsRepo = FolderPlaybackPrefsRepositoryImpl.get(context),
        ) as T
    }
}
