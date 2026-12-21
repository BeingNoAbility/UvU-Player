package io.github.beingnoability.uvuplayer.webdav

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageBatch
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.WebDavSearchScope
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTarget
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTimeout
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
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

data class WebDavSettingsState(
    val webdavDefaultDirectory: String = "/",
    val webdavSortPreset: WebDavSortPreset = WebDavSortPreset.DEFAULT,
    val webdavShowBreadcrumb: Boolean = true,
    val webdavAutoEnterSeasonFolder: Boolean = false,
    val webdavSeasonFolderPattern: String = "Season*",
    val webdavEnableSearch: Boolean = true,
    val webdavSearchScope: WebDavSearchScope = WebDavSearchScope.CURRENT_WITH_DEPTH,
    val webdavSearchDepthLimit: Int = 3,
    val webdavSearchTargets: Set<WebDavSearchTarget> = WebDavSearchTarget.DEFAULT,
    val webdavSearchTimeout: WebDavSearchTimeout = WebDavSearchTimeout.SECONDS_30,
    val webdavSearchRequestInterval: Int = 100,
    val webdavSearchMaxResults: Int = 500,
)

/**
 * 独立 WebDAV 浏览与搜索设置存储：
 * 从全局 SettingsState 剥离 12 项配置，严格沿用原 DataStore 键名以保证存量用户配置零丢失迁移。
 */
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
            val next = transform(_state.value)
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

        return WebDavSettingsState(
            webdavDefaultDirectory = readString(KEY_DEFAULT_DIRECTORY, "/") ?: "/",
            webdavSortPreset = WebDavSortPreset.fromValue(readString(KEY_SORT_PRESET, "default")),
            webdavShowBreadcrumb = readBoolean(KEY_SHOW_BREADCRUMB, true),
            webdavAutoEnterSeasonFolder = readBoolean(KEY_AUTO_ENTER_SEASON_FOLDER, false),
            webdavSeasonFolderPattern = readString(KEY_SEASON_FOLDER_PATTERN, "Season*") ?: "Season*",
            webdavEnableSearch = readBoolean(KEY_ENABLE_SEARCH, true),
            webdavSearchScope = WebDavSearchScope.fromValue(readString(KEY_SEARCH_SCOPE, "current_with_depth")),
            webdavSearchDepthLimit = readInt(KEY_SEARCH_DEPTH_LIMIT, 3),
            webdavSearchTargets = WebDavSearchTarget.fromValues(
                readString(KEY_SEARCH_TARGETS, "folder,video")?.split(",").orEmpty(),
            ),
            webdavSearchTimeout = WebDavSearchTimeout.fromSeconds(readInt(KEY_SEARCH_TIMEOUT, 30)),
            webdavSearchRequestInterval = readInt(KEY_SEARCH_REQUEST_INTERVAL, 100),
            webdavSearchMaxResults = readInt(KEY_SEARCH_MAX_RESULTS, 500),
        )
    }

    private fun StorageBatch.writeToBatch(s: WebDavSettingsState) {
        putString(KEY_DEFAULT_DIRECTORY, s.webdavDefaultDirectory)
        putString(KEY_SORT_PRESET, s.webdavSortPreset.value)
        putBoolean(KEY_SHOW_BREADCRUMB, s.webdavShowBreadcrumb)
        putBoolean(KEY_AUTO_ENTER_SEASON_FOLDER, s.webdavAutoEnterSeasonFolder)
        putString(KEY_SEASON_FOLDER_PATTERN, s.webdavSeasonFolderPattern)
        putBoolean(KEY_ENABLE_SEARCH, s.webdavEnableSearch)
        putString(KEY_SEARCH_SCOPE, s.webdavSearchScope.value)
        putInt(KEY_SEARCH_DEPTH_LIMIT, s.webdavSearchDepthLimit)
        putString(KEY_SEARCH_TARGETS, s.webdavSearchTargets.joinToString(",") { it.value })
        putInt(KEY_SEARCH_TIMEOUT, s.webdavSearchTimeout.seconds)
        putInt(KEY_SEARCH_REQUEST_INTERVAL, s.webdavSearchRequestInterval)
        putInt(KEY_SEARCH_MAX_RESULTS, s.webdavSearchMaxResults)
    }

    companion object {
        const val KEY_DEFAULT_DIRECTORY = "webdavDefaultDirectory"
        const val KEY_SORT_PRESET = "webdavSortPreset"
        const val KEY_SHOW_BREADCRUMB = "webdavShowBreadcrumb"
        const val KEY_AUTO_ENTER_SEASON_FOLDER = "webdavAutoEnterSeasonFolder"
        const val KEY_SEASON_FOLDER_PATTERN = "webdavSeasonFolderPattern"
        const val KEY_ENABLE_SEARCH = "webdavEnableSearch"
        const val KEY_SEARCH_SCOPE = "webdavSearchScope"
        const val KEY_SEARCH_DEPTH_LIMIT = "webdavSearchDepthLimit"
        const val KEY_SEARCH_TARGETS = "webdavSearchTargets"
        const val KEY_SEARCH_TIMEOUT = "webdavSearchTimeout"
        const val KEY_SEARCH_REQUEST_INTERVAL = "webdavSearchRequestInterval"
        const val KEY_SEARCH_MAX_RESULTS = "webdavSearchMaxResults"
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
