package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.platform.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

internal interface QueueAndTimerHost {
    val currentUiState: PlayerSessionUiState
    val latestSettings: PlayerSessionSettings
    val activeLoadRequestId: Long
    fun updateUiState(transform: (PlayerSessionUiState) -> PlayerSessionUiState)
    fun showToast(message: String)
    fun requestPlay()
    fun requestPause()
    fun performSeekTo(targetMs: Long, exact: Boolean = true)
    fun syncMediaSessionState(force: Boolean)
    fun onQueueSelectionCommitted(index: Int, updatedQueue: PlaybackQueue)
    fun launchQueueIndex(request: PlayerLaunchRequest)
    fun onTerminalPlaybackCompleted()
}

internal enum class PostPauseEofAction {
    SLEEP_TIMER_END_OF_EPISODE,
    REPEAT_ONE,
    AUTO_NEXT,
    TERMINAL_PAUSE,
}

internal fun resolvePostPauseEofAction(
    sleepTimerMode: SleepTimerMode,
    endBehavior: PlaybackEndBehavior,
    hasNextEpisode: Boolean,
): PostPauseEofAction = when {
    sleepTimerMode == SleepTimerMode.END_OF_EPISODE -> PostPauseEofAction.SLEEP_TIMER_END_OF_EPISODE
    endBehavior == PlaybackEndBehavior.REPEAT_ONE -> PostPauseEofAction.REPEAT_ONE
    endBehavior == PlaybackEndBehavior.AUTO_NEXT && hasNextEpisode -> PostPauseEofAction.AUTO_NEXT
    else -> PostPauseEofAction.TERMINAL_PAUSE
}

/**
 * 剧集防抖切换、同目录队列异步补建、睡眠定时与 EOF 自动连播倒计时调度器；
 * 通过 [QueueAndTimerHost] 与主 ViewModel 通信，保持 `_uiState` / `activeLoadRequestId` 单点写入所有权。
 */
internal class PlayerSessionQueueAndTimer(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val subtitleTrackCoordinator: SubtitleAndTrackCoordinator,
    private val host: QueueAndTimerHost,
) {
    private var episodeSwitchDebounceJob: Job? = null
    private var autoNextCountdownJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var siblingQueueBuildJob: Job? = null
    @Volatile private var pendingDebouncedQueueIndex: Int? = null

    fun selectQueueIndex(index: Int) {
        cancelAutoNextCountdown()
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        val currentQueue = host.currentUiState.queue ?: return
        if (index !in currentQueue.items.indices) return
        val updatedQueue = currentQueue.copy(currentIndex = index)
        host.onQueueSelectionCommitted(index, updatedQueue)
        val curReq = host.currentUiState.currentRequest
        host.launchQueueIndex(
            PlayerLaunchRequest.fromQueueItem(
                item = updatedQueue.items[index],
                updatedQueue = updatedQueue,
                launchSessionToken = curReq?.launchSessionToken,
                persistHistoryOverride = curReq?.persistHistoryOverride,
            ),
        )
    }

    fun stepEpisode(delta: Int) {
        cancelAutoNextCountdown()
        val currentQueue = host.currentUiState.queue ?: return
        if (currentQueue.items.size <= 1) return
        val baseIndex = pendingDebouncedQueueIndex ?: currentQueue.currentIndex
        val targetIndex = baseIndex + delta
        if (targetIndex < 0) {
            host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_first_episode, "Already at the first episode"))
            return
        }
        if (targetIndex > currentQueue.items.lastIndex) {
            host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_last_episode, "Already at the last episode"))
            return
        }
        pendingDebouncedQueueIndex = targetIndex
        val optimisticQueue = currentQueue.copy(currentIndex = targetIndex)
        val targetItem = optimisticQueue.items[targetIndex]
        host.updateUiState { state ->
            state.copy(queue = optimisticQueue, prepared = state.prepared?.copy(playTitle = targetItem.title))
        }
        host.showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_switching_episode,
                "Switching to episode ${targetIndex + 1}/${optimisticQueue.items.size}",
                targetIndex + 1,
                optimisticQueue.items.size,
            ),
        )
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = scope.launch {
            delay(PlayerSessionViewModel.EPISODE_SWITCH_DEBOUNCE_MS)
            val committedIndex = pendingDebouncedQueueIndex ?: return@launch
            pendingDebouncedQueueIndex = null
            episodeSwitchDebounceJob = null
            val latestQueue = host.currentUiState.queue ?: return@launch
            if (committedIndex !in latestQueue.items.indices) return@launch
            val committedQueue = latestQueue.copy(currentIndex = committedIndex)
            val activeIndex = host.currentUiState.currentRequest?.queue?.currentIndex
            if (activeIndex != null && committedIndex == activeIndex) {
                val activeTitle = host.currentUiState.currentRequest?.title ?: committedQueue.items[committedIndex].title
                host.updateUiState { state ->
                    state.copy(queue = committedQueue, prepared = state.prepared?.copy(playTitle = activeTitle))
                }
                return@launch
            }
            host.onQueueSelectionCommitted(committedIndex, committedQueue)
            val curReq = host.currentUiState.currentRequest
            host.launchQueueIndex(
                PlayerLaunchRequest.fromQueueItem(
                    item = committedQueue.items[committedIndex],
                    updatedQueue = committedQueue,
                    launchSessionToken = curReq?.launchSessionToken,
                    persistHistoryOverride = curReq?.persistHistoryOverride,
                ),
            )
        }
    }

    fun cancelPendingEpisodeSwitchAndRollback() {
        val hadPending = episodeSwitchDebounceJob != null || pendingDebouncedQueueIndex != null
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        if (!hadPending) return
        val req = host.currentUiState.currentRequest ?: return
        val restoredQueue = req.queue ?: host.currentUiState.queue
        val restoredTitle = req.title.ifBlank { restoredQueue?.items?.getOrNull(restoredQueue.currentIndex)?.title.orEmpty() }
        host.updateUiState { state ->
            state.copy(
                queue = restoredQueue,
                prepared = if (restoredTitle.isNotBlank()) state.prepared?.copy(playTitle = restoredTitle) else state.prepared,
            )
        }
    }

    fun launchSiblingQueueRebuildIfNeeded(
        requestId: Long,
        prepared: PreparedEpisodeInfo,
        episodeSiblingNamesFlow: MutableStateFlow<List<String>>,
    ) {
        if (host.currentUiState.queue != null) return
        siblingQueueBuildJob?.cancel()
        siblingQueueBuildJob = scope.launch {
            val provider = MediaSourceRegistry.find(prepared.providerId) ?: return@launch
            val siblingCtx = subtitleTrackCoordinator.buildSiblingMediaContext(prepared)
            val fallbackMedia = PlayableMedia(
                url = prepared.recordUrl.ifBlank { prepared.playUrl },
                headers = prepared.headers,
                title = prepared.playTitle.ifBlank { prepared.recordTitle },
                sourceKind = prepared.sourceKind,
                providerId = prepared.providerId,
                contentUri = prepared.contentUri,
                mediaKey = prepared.mediaKey ?: prepared.recordKey,
                fileSizeBytes = prepared.fileSizeBytes,
                metadataBag = prepared.metadataBag,
            )
            val rebuilt = withTimeoutOrNull(PlayerSessionViewModel.SIBLING_QUEUE_BUILD_TIMEOUT_MS) {
                runSuspendCatching {
                    provider.buildSiblingQueue(context = appContext, media = siblingCtx, fallbackMedia = fallbackMedia)
                }.getOrNull()
            }
            if (rebuilt != null && rebuilt.items.size > 1 &&
                host.activeLoadRequestId == requestId &&
                host.currentUiState.queue == null
            ) {
                host.updateUiState { state ->
                    state.copy(queue = rebuilt, currentRequest = state.currentRequest?.copy(queue = rebuilt))
                }
                host.syncMediaSessionState(true)
                episodeSiblingNamesFlow.value = EpisodeLoader.extractExtensionSiblingNames(rebuilt)
                host.onQueueSelectionCommitted(rebuilt.currentIndex, rebuilt)
            }
        }
    }

    fun handlePostPauseEofTransition(currentLoadId: Long) {
        val queue = host.currentUiState.queue
        val nextIndex = queue?.let { it.currentIndex + 1 }?.takeIf { it in queue.items.indices }
        when (
            resolvePostPauseEofAction(
                sleepTimerMode = host.currentUiState.sleepTimerMode,
                endBehavior = host.latestSettings.playback.playbackEndBehavior,
                hasNextEpisode = nextIndex != null,
            )
        ) {
            PostPauseEofAction.SLEEP_TIMER_END_OF_EPISODE -> {
                cancelSleepTimer()
                host.updateUiState { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_sleep_ep_done,
                        "Episode finished; sleep timer paused playback",
                    ),
                )
            }
            PostPauseEofAction.REPEAT_ONE -> {
                host.performSeekTo(0L, exact = true)
                host.requestPlay()
            }
            PostPauseEofAction.AUTO_NEXT -> {
                if (queue != null && nextIndex != null) {
                    startAutoNextCountdown(currentLoadId, nextIndex, queue.items[nextIndex].title)
                } else {
                    host.onTerminalPlaybackCompleted()
                }
            }
            PostPauseEofAction.TERMINAL_PAUSE -> host.onTerminalPlaybackCompleted()
        }
    }

    fun setSleepTimer(mode: SleepTimerMode) {
        cancelSleepTimer()
        when (mode) {
            SleepTimerMode.OFF -> {
                host.updateUiState { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
                host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_sleep_cancelled, "Sleep timer cancelled"))
            }
            SleepTimerMode.END_OF_EPISODE -> {
                host.updateUiState { it.copy(sleepTimerMode = SleepTimerMode.END_OF_EPISODE, sleepTimerRemainingSec = null) }
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_sleep_end_of_ep,
                        "Playback will pause after this episode",
                    ),
                )
            }
            SleepTimerMode.MINUTES_15,
            SleepTimerMode.MINUTES_30,
            SleepTimerMode.MINUTES_60,
            -> {
                val minutes = mode.durationMinutes ?: return
                val totalSec = minutes * 60
                host.updateUiState { it.copy(sleepTimerMode = mode, sleepTimerRemainingSec = totalSec) }
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_sleep_scheduled,
                        "Sleep timer: pausing in $minutes min",
                        minutes,
                    ),
                )
                sleepTimerJob = scope.launch {
                    for (rem in totalSec downTo 1) {
                        host.updateUiState { it.copy(sleepTimerRemainingSec = rem) }
                        delay(1_000L)
                    }
                    sleepTimerJob = null
                    host.updateUiState { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
                    host.requestPause()
                    host.showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sleep_triggered,
                            "Sleep timer reached; playback paused",
                        ),
                    )
                }
            }
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
    }

    fun cancelAutoNextCountdown() {
        autoNextCountdownJob?.cancel()
        autoNextCountdownJob = null
        if (host.currentUiState.autoNextCountdownSec != null) {
            host.updateUiState {
                it.copy(autoNextCountdownSec = null, autoNextTargetTitle = null, autoNextTargetIndex = null)
            }
        }
    }

    fun triggerAutoNextNow() {
        val targetIndex = host.currentUiState.autoNextTargetIndex
        cancelAutoNextCountdown()
        if (targetIndex != null) selectQueueIndex(targetIndex) else stepEpisode(1)
    }

    private fun startAutoNextCountdown(loadId: Long, nextIndex: Int, nextTitle: String) {
        autoNextCountdownJob?.cancel()
        autoNextCountdownJob = scope.launch {
            for (sec in PlayerSessionViewModel.AUTO_NEXT_COUNTDOWN_SECONDS downTo 1) {
                if (host.activeLoadRequestId != loadId ||
                    host.latestSettings.playback.playbackEndBehavior != PlaybackEndBehavior.AUTO_NEXT
                ) {
                    return@launch
                }
                host.updateUiState {
                    it.copy(autoNextCountdownSec = sec, autoNextTargetTitle = nextTitle, autoNextTargetIndex = nextIndex)
                }
                delay(1_000L)
            }
            if (host.activeLoadRequestId == loadId &&
                host.latestSettings.playback.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT
            ) {
                autoNextCountdownJob = null
                host.updateUiState {
                    it.copy(autoNextCountdownSec = null, autoNextTargetTitle = null, autoNextTargetIndex = null)
                }
                selectQueueIndex(nextIndex)
            }
        }
    }

    fun cancelEpisodeJobs() {
        cancelAutoNextCountdown()
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        siblingQueueBuildJob?.cancel()
        siblingQueueBuildJob = null
    }
}

internal fun resolveSessionEngineSwitchOverride(
    targetKind: PlaybackEngineKind,
    mediaInfo: MediaInfo?,
    canDecodeDv5Hardware: Boolean,
): SessionEngineOverride = when (targetKind) {
    PlaybackEngineKind.MEDIA3 -> SessionEngineOverride.ForceMedia3
    PlaybackEngineKind.MPV -> {
        val profile: MpvLaunchProfile? = when {
            mediaInfo == null && !canDecodeDv5Hardware -> null
            mediaInfo?.hdrInfo?.dolbyVisionProfile == 5 && !canDecodeDv5Hardware -> MpvLaunchProfile.DV5_TONEMAP
            else -> MpvLaunchProfile.COMPAT_SW
        }
        SessionEngineOverride.ForceMpv(profile)
    }
}

/** 严格边沿触发的 EOF 处理决策：仅在 `!eof` 时自然复位闩锁，杜绝重播/回拖过渡缓冲帧二次命中 EOF。 */
internal data class EofHandlingDecision(
    val shouldTriggerEof: Boolean,
    val nextEofHandledForLoadId: Long,
)

internal fun resolveEofHandlingDecision(
    eof: Boolean,
    currentLoadId: Long,
    eofHandledForLoadId: Long,
    resumeReady: Boolean,
): EofHandlingDecision {
    if (!eof) {
        val nextLatch = if (currentLoadId > 0L && eofHandledForLoadId == currentLoadId) -1L else eofHandledForLoadId
        return EofHandlingDecision(shouldTriggerEof = false, nextEofHandledForLoadId = nextLatch)
    }
    if (currentLoadId <= 0L || eofHandledForLoadId == currentLoadId || !resumeReady) {
        return EofHandlingDecision(shouldTriggerEof = false, nextEofHandledForLoadId = eofHandledForLoadId)
    }
    return EofHandlingDecision(shouldTriggerEof = true, nextEofHandledForLoadId = currentLoadId)
}

/** 0.1s 步进精确舍入（杜绝 IEEE-754 `0.7 + 0.1 = 0.7999...` 截断导致卡死在 +0.7s 或跳档）。 */
internal fun stepSubDelaySec(currentSec: Double, deltaSec: Double): Double {
    val stepped = ((currentSec + deltaSec) * 10.0).roundToInt() / 10.0
    val clamped = stepped.coerceIn(-30.0, 30.0)
    return if (clamped == -0.0) 0.0 else clamped
}

class PlayerSessionViewModelFactory(
    private val appContext: Context,
    private val isTvDevice: Boolean,
    private val appLogger: AppLogger?,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(PlayerSessionViewModel::class.java)) {
            return PlayerSessionViewModel(appContext.applicationContext, isTvDevice, appLogger) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
