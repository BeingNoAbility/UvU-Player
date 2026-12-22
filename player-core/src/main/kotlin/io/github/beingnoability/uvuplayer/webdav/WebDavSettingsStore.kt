package io.github.beingnoability.uvuplayer.webdav

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageBatch
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.domain.snapBrowserSearchDepthLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 跨协议文件浏览偏好（WebDAV / SMB / Local 统一消费）：
 * - `webdavSortPreset`：浏览页顶栏原地排序并双向持久化；
 * - `webdavAutoEnterSeasonFolder`：WebDAV / SMB 共用自动进入季度子目录；
 * - `webdavSearchDepthLimit`：WebDAV / SMB 统一搜索递归深度（合法档位 `{0, 2, 3, 5}`，0=仅当前目录）。
 */
data class WebDavSettingsState(
    val webdavSortPreset: WebDavSortPreset = WebDavSortPreset.DEFAULT,
    val webdavAutoEnterSeasonFolder: Boolean = false,
    val webdavSearchDepthLimit: Int = 3,
)

class WebDavSettingsStore(
    private val storage: Storage,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _state = MutableStateFlow(WebDavSettingsState())
    val state: StateFlow<WebDavSettingsState> = _state.asStateFlow()

    private val loadComplete = CompletableDeferred<Unit>()
    private val updateMutex = Mutex()
    private val loadMutex = Mutex()

    init {
        scope.launch {
            try {
                loadFromStorage()
            } finally {
                loadComplete.complete(Unit)
            }
        }
    }

    suspend fun awaitLoaded() = loadComplete.await()

    suspend fun reload() {
        loadFromStorage()
    }

    suspend fun update(transform: (WebDavSettingsState) -> WebDavSettingsState) {
        loadComplete.await()
        updateMutex.withLock {
            val raw = transform(_state.value)
            val next = raw.copy(webdavSearchDepthLimit = snapBrowserSearchDepthLimit(raw.webdavSearchDepthLimit))
            storage.edit { writeToBatch(next) }
            _state.value = next
        }
    }

    private suspend fun loadFromStorage() {
        loadMutex.withLock {
            updateMutex.withLock {
                try {
                    _state.value = readState()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    _state.value = WebDavSettingsState()
                }
            }
        }
    }

    private suspend fun readState(): WebDavSettingsState {
        val snapshot = storage.readSnapshot()
        suspend fun readString(key: String, default: String? = null): String? =
            if (snapshot != null) snapshot.getString(key, default) else storage.getString(key, default)
        suspend fun readBoolean(key: String, default: Boolean = false): Boolean =
            if (snapshot != null) snapshot.getBoolean(key, default) else storage.getBoolean(key, default)
        suspend fun readInt(key: String, default: Int = 0): Int =
            if (snapshot != null) snapshot.getInt(key, default) else storage.getInt(key, default)

        val storedDepth = readInt(KEY_SEARCH_DEPTH_LIMIT, 3)
        return WebDavSettingsState(
            webdavSortPreset = WebDavSortPreset.fromValue(readString(KEY_SORT_PRESET, "default")),
            webdavAutoEnterSeasonFolder = readBoolean(KEY_AUTO_ENTER_SEASON_FOLDER, false),
            webdavSearchDepthLimit = snapBrowserSearchDepthLimit(storedDepth),
        )
    }

    private fun StorageBatch.writeToBatch(s: WebDavSettingsState) {
        putString(KEY_SORT_PRESET, s.webdavSortPreset.value)
        putBoolean(KEY_AUTO_ENTER_SEASON_FOLDER, s.webdavAutoEnterSeasonFolder)
        putInt(KEY_SEARCH_DEPTH_LIMIT, snapBrowserSearchDepthLimit(s.webdavSearchDepthLimit))
    }

    companion object {
        const val KEY_SORT_PRESET = "webdavSortPreset"
        const val KEY_AUTO_ENTER_SEASON_FOLDER = "webdavAutoEnterSeasonFolder"
        const val KEY_SEARCH_DEPTH_LIMIT = "webdavSearchDepthLimit"
        const val DEFAULT_SEARCH_TIMEOUT_SECONDS = 30
        const val DEFAULT_SEARCH_REQUEST_INTERVAL_MS = 100
        const val DEFAULT_SEARCH_MAX_RESULTS = 500
    }
}

object WebDavSettingsStoreProvider {
    @Volatile
    private var instance: WebDavSettingsStore? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun get(context: Context): WebDavSettingsStore =
        instance ?: synchronized(this) {
            instance ?: WebDavSettingsStore(
                SettingsRepositoryProvider.storage(context.applicationContext),
                scope,
            ).also { instance = it }
        }
}
