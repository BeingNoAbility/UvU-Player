package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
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
    val loading: Boolean = true,
    val loadError: String? = null,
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

    fun onProvidersVisible(providers: List<MediaSourceProvider>) {
        val ids = providers.map { it.providerId }
        val providersChanged = lastLoadedProviderIds != ids
        if (!hasLoadedOnce || providersChanged || _uiState.value.loadError != null) {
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
            )
        }
        refreshJob = coroutineScope.launch {
            runSuspendCatching {
                sourceOperationMutex.withLock {
                    withContext(ioDispatcher) { loadProvidersItems(providers) }
                }
            }.fold(
                onSuccess = { loaded ->
                    hasLoadedOnce = true
                    lastLoadedProviderIds = ids
                    _uiState.update { current ->
                        current.copy(
                            items = loaded,
                            loading = false,
                            loadError = null,
                        )
                    }
                },
                onFailure = {
                    _uiState.update { current ->
                        current.copy(
                            loading = false,
                            loadError = if (current.items.isEmpty() || force) "媒体源加载失败，请重试" else current.loadError,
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
        _uiState.update { it.copy(mutationInProgress = true, loadError = null) }
        coroutineScope.launch {
            try {
                sourceOperationMutex.withLock {
                    runSuspendCatching {
                        withContext(ioDispatcher) {
                            removeProviderItem(provider, itemId)
                        }
                    }.onSuccess {
                        val reloaded = runSuspendCatching {
                            withContext(ioDispatcher) { loadProvidersItems(managedProviders) }
                        }
                        reloaded.fold(
                            onSuccess = { loaded ->
                                hasLoadedOnce = true
                                lastLoadedProviderIds = managedProviders.map { it.providerId }
                                _uiState.update { current ->
                                    current.copy(
                                        items = loaded,
                                        loading = false,
                                        loadError = null,
                                    )
                                }
                            },
                            onFailure = {
                                _uiState.update { current -> current.copy(loadError = "媒体源加载失败，请重试") }
                            },
                        )
                    }.onFailure {
                        _uiState.update { current -> current.copy(loadError = "媒体源删除失败") }
                    }
                }
            } finally {
                _uiState.update { it.copy(mutationInProgress = false) }
            }
        }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(loadError = message) }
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
        ) as T
    }
}
