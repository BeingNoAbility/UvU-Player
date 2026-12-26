package io.github.beingnoability.uvuplayer.ui.recent

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class RecentPlayUiState(
    val records: List<PlaybackRecord> = emptyList(),
    val pendingDeleteKeys: Set<String> = emptySet(),
    val loading: Boolean = true,
    val errorMessage: String? = null,
    @param:StringRes val errorMessageRes: Int? = null,
) {
    val visibleRecords: List<PlaybackRecord>
        get() = if (pendingDeleteKeys.isEmpty()) {
            records
        } else {
            records.filterNot { it.media_key in pendingDeleteKeys }
        }
}

/**
 * 首页级「继续观看」状态托管：
 * - 生命周期挂载于 `HomeRoute`，切换 Tab 零闪白转圈；
 * - 内置安全延迟撤销删除队列：仅在定时到期或遇到连删第 2 条 / 切 Tab / 点击播放 / 清空全部 / `onCleared()`
 *   时经独立非取消 IO 作用域按序执行 `deleteByKey` + `PlayerExtensionHost.notifyMediaHistoryRemoved`，
 *   杜绝进程/页面退出丢删或误伤插件匹配缓存。
 */
class RecentPlayViewModel(
    private val playbackRepo: PlaybackRecordRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scopeOverride: CoroutineScope? = null,
    private val commitScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    private val undoWindowMs: Long = DEFAULT_UNDO_WINDOW_MS,
    private val runWriteBarrier: suspend (suspend () -> Unit) -> Unit = { block ->
        PlaybackProgressWriter.default.runBarrier {
            withContext(ioDispatcher) { block() }
        }
    },
    private val flushProgressWriter: suspend () -> Unit = {
        PlaybackProgressWriter.default.flush()
    },
    private val onNotifyHistoryRemoved: (String) -> Unit = PlayerExtensionHost::notifyMediaHistoryRemoved,
    private val onNotifyHistoryCleared: () -> Unit = PlayerExtensionHost::notifyMediaHistoryCleared,
    private val onDeleteThumbnail: (String) -> Unit = {},
    private val onDeleteAllThumbnails: () -> Unit = {},
    private val folderPrefsRepo: FolderPlaybackPrefsRepository? = null,
) : ViewModel() {

    private val workScope: CoroutineScope get() = scopeOverride ?: viewModelScope
    private val _uiState = MutableStateFlow(RecentPlayUiState())
    val uiState: StateFlow<RecentPlayUiState> = _uiState.asStateFlow()

    private val commitMutex = Mutex()
    private val pendingOrder = LinkedHashSet<String>()
    private var undoTimerJob: Job? = null
    private var refreshJob: Job? = null

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = workScope.launch {
            _uiState.update { state ->
                state.copy(loading = state.records.isEmpty(), errorMessage = null, errorMessageRes = null)
            }
            runSuspendCatching {
                flushProgressWriter()
                withContext(ioDispatcher) { playbackRepo.listPage(200, 0) }
            }.fold(
                onSuccess = { loaded ->
                    _uiState.update { state ->
                        val pending = synchronized(pendingOrder) { pendingOrder.toSet() }
                        state.copy(
                            records = loaded,
                            pendingDeleteKeys = pending,
                            loading = false,
                            errorMessage = null,
                            errorMessageRes = null,
                        )
                    }
                },
                onFailure = {
                    _uiState.update { state ->
                        state.copy(
                            loading = false,
                            errorMessage = null,
                            errorMessageRes = R.string.ui_recent_load_failed,
                        )
                    }
                },
            )
        }
    }

    fun reportError(message: String?) {
        _uiState.update { it.copy(errorMessage = message, errorMessageRes = null) }
    }

    /**
     * 安排一条延迟可撤销删除：
     * 若队列中已有前一条待删记录，立即在后台按序提交前一条，避免 Snackbar 被覆盖后前一条丢失。
     */
    fun scheduleUndoableDelete(mediaKey: String) {
        val previousKeys = synchronized(pendingOrder) {
            val existing = pendingOrder.filter { it != mediaKey }
            pendingOrder.removeAll(existing.toSet())
            pendingOrder.add(mediaKey)
            existing
        }
        undoTimerJob?.cancel()
        if (previousKeys.isNotEmpty()) {
            launchSequentialCommit(previousKeys)
        }
        _uiState.update { state ->
            val removedPrevious = previousKeys.toSet()
            state.copy(
                records = if (removedPrevious.isEmpty()) state.records else state.records.filterNot { it.media_key in removedPrevious },
                pendingDeleteKeys = synchronized(pendingOrder) { pendingOrder.toSet() },
                errorMessage = null,
                errorMessageRes = null,
            )
        }
        undoTimerJob = workScope.launch {
            delay(undoWindowMs)
            commitSpecificKey(mediaKey)
        }
    }

    fun undoDelete(mediaKey: String): Boolean {
        val removed = synchronized(pendingOrder) { pendingOrder.remove(mediaKey) }
        if (!removed) return false
        undoTimerJob?.cancel()
        undoTimerJob = null
        _uiState.update { state ->
            state.copy(pendingDeleteKeys = synchronized(pendingOrder) { pendingOrder.toSet() })
        }
        return true
    }

    /** 仅提交指定的一条待删记录（用于某条 Snackbar 自然消失或被替换时，绝不误删队列中更新的待删记录）。 */
    fun commitPendingDelete(mediaKey: String): Job? = commitSpecificKey(mediaKey)

    /** 立即在独立非取消 IO 作用域按序提交全部待删记录（切 Tab / 播放 / 退出页面时调用）。 */
    fun flushPendingDeletes(): Job? {
        undoTimerJob?.cancel()
        undoTimerJob = null
        val keysToCommit = synchronized(pendingOrder) {
            val snapshot = pendingOrder.toList()
            pendingOrder.clear()
            snapshot
        }
        if (keysToCommit.isEmpty()) return null
        val committedSet = keysToCommit.toSet()
        _uiState.update { state ->
            state.copy(
                records = state.records.filterNot { it.media_key in committedSet },
                pendingDeleteKeys = emptySet(),
            )
        }
        return launchSequentialCommit(keysToCommit)
    }

    /** 立即删除一条记录（用于 TV 操作菜单的直接移除，同时冲刷队列中已有的待删项）。 */
    fun deleteImmediately(mediaKey: String): Job {
        flushPendingDeletes()
        _uiState.update { state ->
            state.copy(
                records = state.records.filterNot { it.media_key == mediaKey },
                pendingDeleteKeys = emptySet(),
            )
        }
        return launchSequentialCommit(listOf(mediaKey))
    }

    /** 清空全部播放记录（先冲刷待删队列，避免旧定时回调乱序）。 */
    fun clearAll(): Job {
        undoTimerJob?.cancel()
        undoTimerJob = null
        synchronized(pendingOrder) { pendingOrder.clear() }
        _uiState.update {
            it.copy(
                records = emptyList(),
                pendingDeleteKeys = emptySet(),
                errorMessage = null,
                errorMessageRes = null,
            )
        }
        return commitScope.launch {
            commitMutex.withLock {
                runSuspendCatching {
                    runWriteBarrier { playbackRepo.deleteAll() }
                    runSuspendCatching { folderPrefsRepo?.deleteAll() }
                    onDeleteAllThumbnails()
                    onNotifyHistoryCleared()
                }
            }
        }
    }

    /** 「从头播放」前置动作：通过进度屏障原子归零 `position_ms = 0L`，随后再启动播放器。 */
    suspend fun resetProgressForRestart(record: PlaybackRecord) {
        flushPendingDeletes()?.join()
        val resetRecord = record.copy(
            position_ms = 0L,
            watch_progress = 0.0,
            is_completed = 0L,
            last_played_at = System.currentTimeMillis(),
        )
        runWriteBarrier { playbackRepo.upsert(resetRecord) }
        _uiState.update { state ->
            state.copy(
                records = state.records.map { if (it.media_key == record.media_key) resetRecord else it },
            )
        }
    }

    private fun commitSpecificKey(mediaKey: String): Job? {
        val shouldCommit = synchronized(pendingOrder) { pendingOrder.remove(mediaKey) }
        if (!shouldCommit) return null
        _uiState.update { state ->
            state.copy(
                records = state.records.filterNot { it.media_key == mediaKey },
                pendingDeleteKeys = synchronized(pendingOrder) { pendingOrder.toSet() },
            )
        }
        return launchSequentialCommit(listOf(mediaKey))
    }

    private fun launchSequentialCommit(keys: List<String>): Job = commitScope.launch {
        commitMutex.withLock {
            for (key in keys) {
                runSuspendCatching {
                    runWriteBarrier { playbackRepo.deleteByKey(key) }
                    onDeleteThumbnail(key)
                    onNotifyHistoryRemoved(key)
                }
            }
        }
    }

    override fun onCleared() {
        flushPendingDeletes()
        super.onCleared()
    }

    companion object {
        const val DEFAULT_UNDO_WINDOW_MS = 4_500L
    }
}

class RecentPlayViewModelFactory(
    private val playbackRepo: PlaybackRecordRepository,
    private val thumbnailStore: PlaybackThumbnailStore? = null,
    private val folderPrefsRepo: FolderPlaybackPrefsRepository? = null,
    private val appContext: Context? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        createWithFolderPrefs(folderPrefsRepo ?: appContext?.let(FolderPlaybackPrefsRepositoryImpl::get)) as T

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        val resolvedContext = appContext ?: extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
        val resolvedFolderPrefs = folderPrefsRepo ?: resolvedContext?.let(FolderPlaybackPrefsRepositoryImpl::get)
        return createWithFolderPrefs(resolvedFolderPrefs) as T
    }

    private fun createWithFolderPrefs(resolvedFolderPrefs: FolderPlaybackPrefsRepository?): RecentPlayViewModel =
        RecentPlayViewModel(
            playbackRepo = playbackRepo,
            onDeleteThumbnail = { key -> thumbnailStore?.delete(key) },
            onDeleteAllThumbnails = { thumbnailStore?.deleteAll() },
            folderPrefsRepo = resolvedFolderPrefs,
        )
}
