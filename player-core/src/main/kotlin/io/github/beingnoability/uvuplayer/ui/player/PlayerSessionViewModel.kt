package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine
import io.github.beingnoability.uvuplayer.core.player.AudioFocusController
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 统一播放会话协调器 ViewModel（非对称双核终局架构）：
 * - 持有 [SwitchablePlaybackEngine]（默认惰性创建 `Media3PlayerEngine`，按需惰性创建瘦身 `MpvPlayerEngine`）；
 * - 播前轻探测路由、播前错误应用内自动回退、进度落盘与同目录流式字幕由 [EpisodeLoader]、[PlaybackProgressCoordinator]、[SubtitleAndTrackCoordinator] 分工协作。
 */
class PlayerSessionViewModel(
    private val appContext: Context,
    val isTvDevice: Boolean,
    initialLogger: AppLogger?,
    recordRepo: PlaybackRecordRepository = PlaybackRecordRepositoryImpl.get(appContext),
    siblingSubtitleLoader: SiblingSubtitleLoader = SiblingSubtitleLoader(appContext),
    progressWriter: PlaybackProgressWriter = PlaybackProgressWriter.default,
) : ViewModel() {

    val platformInfo: AndroidPlatformInfo = AndroidPlatformInfo(appContext)
    internal val tempFileSession = PlaybackTempFileSession(appContext.cacheDir)

    private val progressCoordinator = PlaybackProgressCoordinator(recordRepo, progressWriter)
    private val subtitleTrackCoordinator = SubtitleAndTrackCoordinator(appContext, tempFileSession, siblingSubtitleLoader)

    @Volatile private var appLogger: AppLogger? = initialLogger
    @Volatile private var latestSettings = PlayerSessionSettings()
    private var lastObservedGlobalSettings: PlayerSessionSettings? = null

    @Volatile private var episodeLoaderRef: EpisodeLoader? = null
    @Volatile private var activeEngineOverride: SessionEngineOverride? = null

    val engine: SwitchablePlaybackEngine = SwitchablePlaybackEngine(
        createMedia3 = {
            Media3PlayerEngine(
                context = appContext.applicationContext,
                platformInfo = platformInfo,
                appLogger = appLogger,
                passthroughModeProvider = { latestSettings.audioPassthroughMode },
                tvRefreshRateModeProvider = { latestSettings.tvRefreshRateMode },
                hdrOverlayBrightnessProvider = { latestSettings.hdrOverlayBrightness },
                enginePreferenceProvider = { latestSettings.enginePreference },
                suppressAutoFallbackProvider = { activeEngineOverride is SessionEngineOverride.ForceMedia3 },
                onCompatibilityFallbackRequired = { _, profile, loadStillAwaitingTerminal ->
                    handleMedia3RuntimeFallback(profile, loadStillAwaitingTerminal)
                },
            )
        },
        createMpv = {
            MpvPlayerEngine(
                context = appContext.applicationContext,
                platformInfo = platformInfo,
                logger = appLogger,
            )
        },
        initialKind = PlaybackEngineKind.MEDIA3,
    )

    private val episodeLoader: EpisodeLoader = EpisodeLoader(
        appContext = appContext,
        engine = engine,
        platformInfo = platformInfo,
        progressCoordinator = progressCoordinator,
    ).also { episodeLoaderRef = it }

    val engineState: StateFlow<PlayerState> = engine.state
    val positionMs: StateFlow<Long> = engine.position
    val mediaInfo: StateFlow<MediaInfo?> = engine.mediaInfo
    val tracks: StateFlow<TrackList> = engine.tracks
    val chapters: StateFlow<List<ChapterInfo>> = engine.chapters
    val activeEngineKind: StateFlow<PlaybackEngineKind> = engine.activeEngineKind
    val engineGeneration: StateFlow<Long> = engine.engineGeneration

    private val _playbackIntent = MutableStateFlow(PlaybackIntent(foreground = true))
    internal val playbackIntent: StateFlow<PlaybackIntent> = _playbackIntent.asStateFlow()

    private val _uiState = MutableStateFlow(PlayerSessionUiState())
    val uiState: StateFlow<PlayerSessionUiState> = _uiState.asStateFlow()

    private val _seekEvents = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    val seekEvents: SharedFlow<Long> = _seekEvents.asSharedFlow()

    private val _pickLocalFileRequests = MutableSharedFlow<PickLocalFileRequest>(extraBufferCapacity = 4)
    val pickLocalFileRequests: SharedFlow<PickLocalFileRequest> = _pickLocalFileRequests.asSharedFlow()

    private val playbackSnapshotFlow = MutableStateFlow(PlaybackStatusSnapshot())
    private val _overlayBrightness = MutableStateFlow(1.0f)
    private val zoomThrottle = VideoZoomThrottleState()

    fun updateEffectiveOverlayBrightness(value: Float) {
        val clamped = value.coerceIn(0.4f, 1.0f)
        if (_overlayBrightness.value != clamped) {
            _overlayBrightness.value = clamped
        }
    }

    internal val audioFocusController = AudioFocusController(
        context = appContext,
        logger = initialLogger,
        onRequestPause = { permanent ->
            _playbackIntent.update { intent ->
                if (permanent) intent.onAudioFocusPermanentLoss() else intent.onAudioFocusTransientLoss()
            }
            engine.pause()
        },
        onRequestResume = {
            _playbackIntent.update { it.onAudioFocusGain() }
        },
    )

    private val loadRequestSeq = AtomicLong(0L)
    @Volatile private var activeLoadRequestId: Long = 0L
    @Volatile private var eofHandledForLoadId: Long = -1L
    private val preservedPortraitCollapsedByExtId = mutableMapOf<String, Boolean>()

    private var loadJob: Job? = null
    private var periodicSaveJob: Job? = null
    private var siblingSubJob: Job? = null
    private var siblingQueueBuildJob: Job? = null
    private var episodeSwitchDebounceJob: Job? = null
    private var autoNextCountdownJob: Job? = null
    private var manualSubJob: Job? = null
    private var extensionAttachJob: Job? = null
    private var toastClearJob: Job? = null
    @Volatile private var pendingDebouncedQueueIndex: Int? = null

    var onQueueSelectionCommitted: ((index: Int, updatedQueue: PlaybackQueue) -> Unit)? = null
    var onRequestThumbnailCapture: ((recordKey: String, positionMs: Long, force: Boolean) -> Unit)? = null

    init {
        viewModelScope.launch { engine.position.collect(progressCoordinator::onPositionUpdate) }
        viewModelScope.launch {
            engine.surfaceAttached.collect { attached ->
                _playbackIntent.update { it.onSurfaceAttachedChanged(attached) }
            }
        }
        viewModelScope.launch {
            combine(_playbackIntent, engine.state, engine.mediaInfo) { intent, state, info ->
                reconcile(intent, state, info)
            }.collect { action ->
                when (action) {
                    PlaybackAction.PLAY -> engine.play()
                    PlaybackAction.PAUSE -> engine.pause()
                    PlaybackAction.NONE -> Unit
                }
            }
        }
        viewModelScope.launch {
            engine.state.collect { state ->
                progressCoordinator.onDurationUpdate(state.durationMs)
                playbackSnapshotFlow.value = PlaybackStatusSnapshot(
                    isPlaying = !state.paused && state.status == PlaybackStatus.PLAYING,
                    isPaused = state.paused,
                    isBuffering = state.buffering,
                    durationMs = state.durationMs,
                    speed = state.rate,
                )
                if (!state.paused && state.status != PlaybackStatus.ENDED && state.status != PlaybackStatus.ERROR) {
                    audioFocusController.requestForPlayback()
                } else if (!audioFocusController.pausedByAudioFocusLoss) {
                    audioFocusController.abandonForPlayback()
                }
                handleEofStateIfNeeded(state)
            }
        }
        viewModelScope.launch { engine.tracks.collect(::applyDefaultTrackSelectionIfNeeded) }
        viewModelScope.launch { engine.userMessages.collect(::showToast) }
    }

    private fun mergeGlobalSettings(incoming: PlayerSessionSettings): PlayerSessionSettings {
        val prevGlobal = lastObservedGlobalSettings
        lastObservedGlobalSettings = incoming
        latestSettings = latestSettings.mergeGlobalUpdate(prevGlobal, incoming)
        return latestSettings
    }

    fun updateSettings(settings: PlayerSessionSettings, logger: AppLogger?) {
        val previous = latestSettings
        val effective = mergeGlobalSettings(settings)
        appLogger = logger
        _uiState.update { it.syncFromSettings(previous, effective) }
        subtitleTrackCoordinator.applySubtitleStyleUpdates(previous, effective, engine)
        if (!engine.needsInit() &&
            (previous.enableLogs != effective.enableLogs ||
                previous.logLevel != effective.logLevel ||
                previous.cacheSize != effective.cacheSize ||
                previous.cacheSecs != effective.cacheSecs ||
                previous.audioOutput != effective.audioOutput ||
                previous.hwdec != effective.hwdec)
        ) {
            engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(effective))
        }
        if (effective.playbackEndBehavior != PlaybackEndBehavior.AUTO_NEXT) {
            cancelAutoNextCountdown()
        }
        applyDefaultTrackSelectionIfNeeded(engine.tracks.value)
    }

    fun submitLaunchRequest(
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings = latestSettings,
        forceReload: Boolean = false,
        engineOverride: SessionEngineOverride? = null,
        explicitResumeMs: Long? = null,
    ) {
        require(request.initialPositionMs >= 0L) { "初始播放位置不能为负数" }
        if (settings !== latestSettings) mergeGlobalSettings(settings)
        if (!forceReload && _uiState.value.currentRequest == request) return

        val requestId = loadRequestSeq.incrementAndGet()
        activeLoadRequestId = requestId
        activeEngineOverride = engineOverride
        cancelActiveEpisodeJobs()
        subtitleTrackCoordinator.resetEpisodeTrackSelectionLatch()
        subtitleTrackCoordinator.clearEpisodeTempSubtitles()

        val previousEpisode = progressCoordinator.activeEpisode
        val previousPos = engine.position.value
        val previousState = engine.state.value
        if (previousEpisode != null) {
            onRequestThumbnailCapture?.invoke(previousEpisode.recordKey, previousPos, true)
            progressCoordinator.enqueueEpisodeSwitch(
                previousEpisode, previousPos, previousState.durationMs, previousState.eof, appLogger,
            )
        }
        _playbackIntent.update { it.onNewLoad(requestId) }

        loadJob = viewModelScope.launch {
            if (activeLoadRequestId != requestId) return@launch

            releaseActiveControllers(preservePortraitCollapse = true)
            progressCoordinator.activateEpisode(null)
            val hadNonZeroZoom = zoomThrottle.currentZoom != 0f
            zoomThrottle.reset()
            _uiState.update { PlayerSessionUiState.forNewEpisode(request, requestId, latestSettings, it.toastMessage) }
            // 每集独立创建兄弟文件名流，杜绝跨集复用导致旧集补建队列串入新集
            val episodeSiblingNamesFlow = MutableStateFlow(EpisodeLoader.extractExtensionSiblingNames(request.queue))

            val startedEpisode = episodeLoader.executeEpisodePipeline(
                scope = viewModelScope,
                request = request,
                settings = latestSettings,
                hadNonZeroZoom = hadNonZeroZoom,
                siblingFileNamesFlow = episodeSiblingNamesFlow.asStateFlow(),
                overlayBrightnessFlow = _overlayBrightness.asStateFlow(),
                isRequestActive = { activeLoadRequestId == requestId },
                playbackSnapshotFlow = playbackSnapshotFlow.asStateFlow(),
                seekEvents = _seekEvents.asSharedFlow(),
                isTvDevice = isTvDevice,
                logger = appLogger,
                onPrepared = { prep -> _uiState.update { it.copy(prepared = prep, credentialError = null, isPreparing = false) } },
                onError = { msg -> _uiState.update { it.copy(isPreparing = false, credentialError = msg) } },
                onAttachJobStarted = { extensionAttachJob = it },
                onControllersAttached = { created ->
                    created.forEach { (extId, controller) ->
                        preservedPortraitCollapsedByExtId[extId]?.let { saved ->
                            runCatching { controller.restorePortraitCompanionCollapsed(saved) }
                        }
                    }
                    _uiState.update { it.copy(controllers = created) }
                },
                onSeekEvent = { _seekEvents.tryEmit(it) },
                onResumeApplied = { targetMs ->
                    _uiState.update { it.copy(resumeReady = true) }
                    _playbackIntent.update { intent ->
                        if (intent.loadId == requestId) intent.onResumeResolved(targetMs, applied = true) else intent
                    }
                    if (targetMs != null && targetMs >= 5_000L) {
                        showToast("已从 ${formatTimeMs(targetMs)} 继续播放")
                    }
                },
                onSeekTo = ::performSeekTo,
                onShowToast = ::showToast,
                onPickLocalFile = { mimeTypes, cb -> _pickLocalFileRequests.tryEmit(PickLocalFileRequest(mimeTypes, cb)) },
                engineOverride = engineOverride,
                explicitResumeMs = explicitResumeMs,
            )
            if (startedEpisode != null && activeLoadRequestId == requestId) {
                startPostResumeTasks(requestId, startedEpisode.first, startedEpisode.second, episodeSiblingNamesFlow)
            }
        }
    }

    fun selectQueueIndex(index: Int) {
        cancelAutoNextCountdown()
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        val currentQueue = _uiState.value.queue ?: return
        if (index !in currentQueue.items.indices) return
        val updatedQueue = currentQueue.copy(currentIndex = index)
        onQueueSelectionCommitted?.invoke(index, updatedQueue)
        submitLaunchRequest(
            PlayerLaunchRequest.fromQueueItem(updatedQueue.items[index], updatedQueue),
            latestSettings,
            forceReload = true,
        )
    }

    fun selectPreviousEpisode() = stepEpisode(-1)

    fun selectNextEpisode() = stepEpisode(1)

    private fun stepEpisode(delta: Int) {
        cancelAutoNextCountdown()
        val currentQueue = _uiState.value.queue ?: return
        if (currentQueue.items.size <= 1) return
        val baseIndex = pendingDebouncedQueueIndex ?: currentQueue.currentIndex
        val targetIndex = baseIndex + delta
        if (targetIndex < 0) {
            showToast("已是第一集")
            return
        }
        if (targetIndex > currentQueue.items.lastIndex) {
            showToast("已是最后一集")
            return
        }
        pendingDebouncedQueueIndex = targetIndex
        val optimisticQueue = currentQueue.copy(currentIndex = targetIndex)
        val targetItem = optimisticQueue.items[targetIndex]
        _uiState.update { state ->
            state.copy(
                queue = optimisticQueue,
                prepared = state.prepared?.copy(playTitle = targetItem.title),
            )
        }
        showToast("切至 第 ${targetIndex + 1}/${optimisticQueue.items.size} 集")
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = viewModelScope.launch {
            delay(EPISODE_SWITCH_DEBOUNCE_MS)
            val committedIndex = pendingDebouncedQueueIndex ?: return@launch
            pendingDebouncedQueueIndex = null
            episodeSwitchDebounceJob = null
            val latestQueue = _uiState.value.queue ?: return@launch
            if (committedIndex !in latestQueue.items.indices) return@launch
            val committedQueue = latestQueue.copy(currentIndex = committedIndex)
            // 250ms 防抖窗口内「下一集 -> 上一集」回到当前在播集时，还原乐观标题并跳过无意义重载
            val activeIndex = _uiState.value.currentRequest?.queue?.currentIndex
            if (activeIndex != null && committedIndex == activeIndex) {
                val activeTitle = _uiState.value.currentRequest?.title ?: committedQueue.items[committedIndex].title
                _uiState.update { state ->
                    state.copy(
                        queue = committedQueue,
                        prepared = state.prepared?.copy(playTitle = activeTitle),
                    )
                }
                return@launch
            }
            onQueueSelectionCommitted?.invoke(committedIndex, committedQueue)
            submitLaunchRequest(
                PlayerLaunchRequest.fromQueueItem(committedQueue.items[committedIndex], committedQueue),
                latestSettings,
                forceReload = true,
            )
        }
    }

    private fun cancelPendingEpisodeSwitchAndRollback() {
        val hadPending = episodeSwitchDebounceJob != null || pendingDebouncedQueueIndex != null
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        if (!hadPending) return
        val req = _uiState.value.currentRequest ?: return
        val restoredQueue = req.queue ?: _uiState.value.queue
        val restoredTitle = req.title.ifBlank {
            restoredQueue?.items?.getOrNull(restoredQueue.currentIndex)?.title.orEmpty()
        }
        _uiState.update { state ->
            state.copy(
                queue = restoredQueue,
                prepared = if (restoredTitle.isNotBlank()) state.prepared?.copy(playTitle = restoredTitle) else state.prepared,
            )
        }
    }

    fun retryCurrentPlayback() {
        cancelAutoNextCountdown()
        cancelPendingEpisodeSwitchAndRollback()
        _uiState.value.currentRequest?.let { req ->
            val reqWithQueue = req.copy(queue = _uiState.value.queue ?: req.queue)
            submitLaunchRequest(reqWithQueue, latestSettings, forceReload = true)
        }
    }

    /** 单次会话双向切换播放内核（Media3 <-> MPV），不篡改全局默认设置。 */
    fun switchSessionEngine(targetKind: PlaybackEngineKind, fromErrorOverlay: Boolean = false) {
        cancelAutoNextCountdown()
        cancelPendingEpisodeSwitchAndRollback()
        val rawReq = _uiState.value.currentRequest ?: return
        val req = rawReq.copy(queue = _uiState.value.queue ?: rawReq.queue)
        val override = when (targetKind) {
            PlaybackEngineKind.MEDIA3 -> SessionEngineOverride.ForceMedia3
            PlaybackEngineKind.MPV -> {
                val info = mediaInfo.value
                val profile: MpvLaunchProfile? = when {
                    info == null && !platformInfo.hdrCapabilities.canDecodeDv5Hardware -> null
                    info?.hdrInfo?.dolbyVisionProfile == 5 && !platformInfo.hdrCapabilities.canDecodeDv5Hardware ->
                        MpvLaunchProfile.DV5_TONEMAP
                    else -> MpvLaunchProfile.COMPAT_SW
                }
                SessionEngineOverride.ForceMpv(profile)
            }
        }
        val explicitResumeMs = if (fromErrorOverlay) {
            null
        } else {
            engine.position.value.coerceAtLeast(0L)
        }
        val label = if (targetKind == PlaybackEngineKind.MPV) "兼容内核 (MPV)" else "Media3 内核"
        showToast("正在本次切换至$label...")
        submitLaunchRequest(
            request = req,
            settings = latestSettings,
            forceReload = true,
            engineOverride = override,
            explicitResumeMs = explicitResumeMs,
        )
    }

    fun requestPlay() {
        cancelAutoNextCountdown()
        _playbackIntent.update { it.onUserPlay() }
        if (_playbackIntent.value.shouldPlay) {
            engine.play()
        }
    }

    fun requestPause() {
        cancelAutoNextCountdown()
        audioFocusController.abandonForPlayback()
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
    }

    fun performSeekTo(targetMs: Long, exact: Boolean = true) {
        cancelAutoNextCountdown()
        val duration = engine.state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        engine.seekTo(clamped, exact = exact)
        _seekEvents.tryEmit(clamped)
    }

    fun onLifecycleStop() {
        cancelAutoNextCountdown()
        cancelPendingEpisodeSwitchAndRollback()
        _playbackIntent.update { it.onForegroundChanged(false) }
        val s = engine.state.value
        val pos = engine.position.value
        progressCoordinator.activeEpisode?.let { active ->
            onRequestThumbnailCapture?.invoke(active.recordKey, pos, true)
        }
        if (!s.paused && s.status == PlaybackStatus.PLAYING) {
            engine.pause()
        }
        progressCoordinator.persistOnLifecycleStop(pos, s.durationMs, s.eof, appLogger)
    }

    fun onLifecycleStart() {
        _playbackIntent.update { it.onForegroundChanged(true) }
    }

    fun prepareForExit() {
        cancelAutoNextCountdown()
        cancelPendingEpisodeSwitchAndRollback()
        _playbackIntent.update { it.onForegroundChanged(false) }
        periodicSaveJob?.cancel()
        val finalState = engine.state.value
        val finalPos = engine.position.value
        progressCoordinator.activeEpisode?.let { active ->
            onRequestThumbnailCapture?.invoke(active.recordKey, finalPos, true)
        }
        if (!finalState.paused && finalState.status == PlaybackStatus.PLAYING) {
            engine.pause()
        }
        progressCoordinator.submitFinalOnCleared(
            progressCoordinator.activeEpisode,
            finalPos,
            finalState.durationMs,
            finalState.eof,
            appLogger,
        )
    }

    fun applyPinchZoomFactor(zoomFactor: Float) {
        zoomThrottle.onZoomFactor(zoomFactor, SystemClock.uptimeMillis())?.let {
            engine.setVideoZoom(zoomFactor)
            _uiState.update { state -> state.copy(activeVideoZoom = zoomFactor) }
        }
    }

    fun finishPinchZoom() {
        zoomThrottle.flushPending()?.let {
            val factor = 2.0.pow(zoomThrottle.currentZoom.toDouble()).toFloat()
            engine.setVideoZoom(factor)
        }
        _uiState.update { state -> state.copy(activeVideoZoom = 2.0.pow(zoomThrottle.currentZoom.toDouble()).toFloat()) }
    }

    fun resetPinchZoom() {
        zoomThrottle.reset()
        engine.setVideoZoom(1.0f)
        _uiState.update { it.copy(activeVideoZoom = 1f) }
    }

    fun selectVideoAspectMode(mode: VideoAspectMode) {
        zoomThrottle.reset()
        _uiState.update { it.copy(videoAspectMode = mode, activeVideoZoom = 1f) }
        engine.setVideoAspectMode(mode)
        showToast("画面比例：${mode.label}")
    }

    fun adjustSubDelay(deltaSec: Double) {
        val next = stepSubDelaySec(_uiState.value.subDelaySec, deltaSec)
        _uiState.update { it.copy(subDelaySec = next) }
        engine.setSubtitleDelayMs((next * 1000.0).toLong())
    }

    fun resetSubDelay() {
        _uiState.update { it.copy(subDelaySec = 0.0) }
        engine.setSubtitleDelayMs(0L)
    }

    fun adjustAudioDelayMs(deltaMs: Long) {
        val next = (_uiState.value.audioDelayMs + deltaMs).coerceIn(-5_000L, 5_000L)
        _uiState.update { it.copy(audioDelayMs = next) }
        engine.setAudioDelayMs(next)
    }

    fun resetAudioDelayMs() {
        _uiState.update { it.copy(audioDelayMs = 0L) }
        engine.setAudioDelayMs(0L)
    }

    fun seekToChapter(chapter: ChapterInfo) {
        performSeekTo(chapter.timeMs)
        showToast("跳转章节：${chapter.title}")
    }

    fun selectSubtitleTrack(id: Int) {
        _uiState.update { it.copy(userPickedSubtitle = true) }
        engine.setSubtitleTrack(id)
    }

    fun selectAudioTrack(id: Int) {
        _uiState.update { it.copy(userPickedAudio = true) }
        engine.setAudioTrack(id)
    }

    fun selectSpeed(rate: Float) = engine.setRate(rate)

    private inline fun applyRuntimeSetting(
        settingsTransform: (PlayerSessionSettings) -> PlayerSessionSettings,
        uiTransform: (PlayerSessionUiState) -> PlayerSessionUiState,
        engineApply: () -> Unit,
    ) {
        latestSettings = settingsTransform(latestSettings)
        _uiState.update(uiTransform)
        engineApply()
    }

    private fun handleMedia3RuntimeFallback(profile: MpvLaunchProfile, loadStillAwaitingTerminal: Boolean) {
        if (latestSettings.enginePreference != io.github.beingnoability.uvuplayer.core.player.EnginePreference.AUTO ||
            activeEngineOverride is SessionEngineOverride.ForceMedia3
        ) {
            return
        }
        if (loadStillAwaitingTerminal) {
            episodeLoaderRef?.notifyRuntimeFallbackNeeded(profile)
            return
        }
        // 已进入 STATE_READY→首帧窗口：通过独立切换协程无错切换到 MPV，不篡改全局 enginePreference=AUTO
        val rawReq = _uiState.value.currentRequest ?: return
        val req = rawReq.copy(queue = _uiState.value.queue ?: rawReq.queue)
        val resumePos = engine.position.value.coerceAtLeast(0L)
        showToast("已自动切换兼容内核播放")
        submitLaunchRequest(
            request = req,
            settings = latestSettings,
            forceReload = true,
            engineOverride = SessionEngineOverride.ForceMpv(profile),
            explicitResumeMs = resumePos,
        )
    }

    fun selectHwdec(mode: String) =
        applyRuntimeSetting({ it.copy(hwdec = mode) }, { it.copy(currentHwdec = mode) }) {
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(hwdec = mode) }
                }
            }
            if (activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(latestSettings))
                showToast("已应用解码模式（部分切换下次加载生效）")
            } else {
                showToast("已保存兼容内核解码模式")
            }
        }

    fun selectAudioOutput(ao: String) =
        applyRuntimeSetting({ it.copy(audioOutput = ao) }, { it.copy(currentAudioOutput = ao) }) {
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(audioOutput = ao) }
                }
            }
            if (activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(latestSettings))
                showToast("已应用音频输出后端（下次加载完全生效）")
            } else {
                showToast("已保存兼容内核音频输出设置")
            }
        }

    fun updateSubScale(value: Float) {
        val clamped = value.coerceIn(0.5f, 2.5f)
        applyRuntimeSetting({ it.copy(subtitleScale = clamped) }, { it.copy(subScale = clamped) }) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitleScale = clamped) }
                }
            }
        }
    }

    fun updateSubBorder(value: Float) {
        val clamped = value.coerceIn(0f, 5f)
        applyRuntimeSetting({ it.copy(subtitleBorderSize = clamped) }, { it.copy(subBorder = clamped) }) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitleBorderSize = clamped) }
                }
            }
        }
    }

    fun updateSubBold(value: Boolean) =
        applyRuntimeSetting({ it.copy(subtitleBold = value) }, { it.copy(subBold = value) }) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitleBold = value) }
                }
            }
        }

    fun updateSubStyleOverride(mode: String) =
        applyRuntimeSetting({ it.copy(subtitleStyleOverride = mode) }, { it.copy(subStyleOverride = mode) }) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitleStyleOverride = mode) }
                }
            }
        }

    fun updateHdrOverlayBrightness(value: Float) {
        val clamped = value.coerceIn(0.4f, 1.0f)
        applyRuntimeSetting({ it.copy(hdrOverlayBrightness = clamped) }, { it.copy(hdrOverlayBrightness = clamped) }) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(hdrOverlayBrightness = clamped) }
                }
            }
        }
    }

    fun setShowEpisodeSheet(visible: Boolean) {
        if (visible) cancelAutoNextCountdown()
        _uiState.update { it.copy(showEpisodeSheet = visible) }
    }

    fun setShowSiblingSubDialog(visible: Boolean) {
        if (visible) cancelAutoNextCountdown()
        _uiState.update { it.copy(showSiblingSubDialog = visible) }
    }

    fun setActiveSideDrawerExtId(extId: String?) {
        if (extId != null) cancelAutoNextCountdown()
        _uiState.update { it.copy(activeSideDrawerExtId = extId) }
    }

    fun setSelectedPortraitCompanionExtId(extId: String?) = _uiState.update { it.copy(selectedPortraitCompanionExtId = extId) }

    fun cancelAutoNextCountdown() {
        autoNextCountdownJob?.cancel()
        autoNextCountdownJob = null
        if (_uiState.value.autoNextCountdownSec != null) {
            _uiState.update {
                it.copy(
                    autoNextCountdownSec = null,
                    autoNextTargetTitle = null,
                    autoNextTargetIndex = null,
                )
            }
        }
    }

    fun triggerAutoNextNow() {
        val targetIndex = _uiState.value.autoNextTargetIndex
        cancelAutoNextCountdown()
        if (targetIndex != null) {
            selectQueueIndex(targetIndex)
        } else {
            selectNextEpisode()
        }
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
        toastClearJob?.cancel()
        toastClearJob = viewModelScope.launch {
            delay(2_200)
            _uiState.update { if (it.toastMessage == message) it.copy(toastMessage = null) else it }
        }
    }

    fun importExternalSubtitle(uri: Uri) {
        val requestId = activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = viewModelScope.launch {
            subtitleTrackCoordinator.importExternalSubtitle(uri).fold(
                onSuccess = { subFile ->
                    if (activeLoadRequestId != requestId) return@fold
                    engine.addExternalSubtitle(
                        ExternalSubtitleSource(
                            displayName = subFile.name,
                            localPath = subFile.absolutePath,
                        ),
                    )
                    _uiState.update { it.copy(userPickedSubtitle = true) }
                },
                onFailure = { error -> showToast("字幕加载失败：${error.message ?: "无法读取"}") },
            )
        }
    }

    fun importExtensionExternalFile(uri: Uri, onUriSelected: (String) -> Unit) {
        viewModelScope.launch {
            subtitleTrackCoordinator.importExtensionExternalFile(uri).fold(
                onSuccess = { onUriSelected(it.absolutePath) },
                onFailure = { error -> showToast("文件读取失败：${error.message ?: "未知错误"}") },
            )
        }
    }

    fun openSiblingSubtitlePicker(onOpened: () -> Unit = {}) {
        val prepared = _uiState.value.prepared ?: return
        viewModelScope.launch {
            val subs = subtitleTrackCoordinator.listAllSiblingSubtitles(prepared)
            if (subs.isEmpty()) showToast("未找到同目录字幕文件")
            else {
                _uiState.update { it.copy(siblingSubs = subs, showSiblingSubDialog = true) }
                onOpened()
            }
        }
    }

    fun selectSiblingSubtitle(picked: SiblingSubtitleLoader.Candidate) {
        _uiState.update { it.copy(showSiblingSubDialog = false) }
        val requestId = activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = viewModelScope.launch {
            val source = subtitleTrackCoordinator.buildExternalSubtitleSource(picked) ?: run {
                if (activeLoadRequestId == requestId) showToast("字幕加载失败：${picked.displayName}")
                return@launch
            }
            if (activeLoadRequestId != requestId) return@launch
            engine.addExternalSubtitle(source)
            _uiState.update { it.copy(userPickedSubtitle = true) }
        }
    }

    private fun handleEofStateIfNeeded(state: PlayerState) {
        val currentLoadId = activeLoadRequestId
        val decision = resolveEofHandlingDecision(
            eof = state.eof,
            currentLoadId = currentLoadId,
            eofHandledForLoadId = eofHandledForLoadId,
            resumeReady = _uiState.value.resumeReady,
        )
        eofHandledForLoadId = decision.nextEofHandledForLoadId
        if (!decision.shouldTriggerEof) return
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
        val queue = _uiState.value.queue
        val nextIndex = queue?.let { it.currentIndex + 1 }?.takeIf { it in queue.items.indices }
        if (latestSettings.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT && nextIndex != null) {
            val nextTitle = queue.items[nextIndex].title
            startAutoNextCountdown(currentLoadId, nextIndex, nextTitle)
        }
    }

    private fun startAutoNextCountdown(loadId: Long, nextIndex: Int, nextTitle: String) {
        autoNextCountdownJob?.cancel()
        autoNextCountdownJob = viewModelScope.launch {
            for (sec in AUTO_NEXT_COUNTDOWN_SECONDS downTo 1) {
                if (activeLoadRequestId != loadId || latestSettings.playbackEndBehavior != PlaybackEndBehavior.AUTO_NEXT) {
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        autoNextCountdownSec = sec,
                        autoNextTargetTitle = nextTitle,
                        autoNextTargetIndex = nextIndex,
                    )
                }
                delay(1_000L)
            }
            if (activeLoadRequestId == loadId && latestSettings.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT) {
                autoNextCountdownJob = null
                _uiState.update {
                    it.copy(
                        autoNextCountdownSec = null,
                        autoNextTargetTitle = null,
                        autoNextTargetIndex = null,
                    )
                }
                selectQueueIndex(nextIndex)
            }
        }
    }

    private fun applyDefaultTrackSelectionIfNeeded(trackList: TrackList) {
        val state = _uiState.value
        subtitleTrackCoordinator.applyDefaultTrackSelectionIfNeeded(
            trackList = trackList,
            settings = latestSettings,
            preparedPresent = state.prepared != null,
            episodeGeneration = state.episodeGeneration,
            userPickedAudio = state.userPickedAudio,
            userPickedSubtitle = state.userPickedSubtitle,
            engine = engine,
        )
    }

    private fun startPostResumeTasks(
        requestId: Long,
        episode: ActiveEpisodeSnapshot,
        prepared: PreparedEpisodeInfo,
        episodeSiblingNamesFlow: MutableStateFlow<List<String>>,
    ) {
        periodicSaveJob?.cancel()
        periodicSaveJob = progressCoordinator.launchPeriodicPersistence(
            viewModelScope, episode, { activeLoadRequestId == requestId }, engine, appLogger,
        )
        siblingSubJob?.cancel()
        siblingSubJob = viewModelScope.launch {
            subtitleTrackCoordinator.autoLoadSiblingSubtitleIfNeeded(
                prepared = prepared,
                episodeGeneration = requestId,
                settings = latestSettings,
                isRequestActive = { activeLoadRequestId == requestId },
                engine = engine,
            )
        }
        // 「继续观看」或外部直达缺队列时，严格在首帧与续播后异步补建同目录剧集队列（3s 超时，绝不阻塞起播）
        if (_uiState.value.queue == null) {
            siblingQueueBuildJob?.cancel()
            siblingQueueBuildJob = viewModelScope.launch {
                val provider = MediaSourceRegistry.find(prepared.providerId) ?: return@launch
                val rebuilt = withTimeoutOrNull(SIBLING_QUEUE_BUILD_TIMEOUT_MS) {
                    runSuspendCatching {
                        provider.buildSiblingQueue(
                            context = appContext,
                            media = PlayableMedia(
                                url = prepared.recordUrl.ifBlank { prepared.playUrl },
                                headers = prepared.headers,
                                title = prepared.playTitle.ifBlank { prepared.recordTitle },
                                sourceKind = prepared.sourceKind,
                                providerId = prepared.providerId,
                                contentUri = prepared.contentUri,
                                mediaKey = prepared.mediaKey ?: prepared.recordKey,
                                fileSizeBytes = prepared.fileSizeBytes,
                                metadataBag = prepared.metadataBag,
                            ),
                        )
                    }.getOrNull()
                }
                if (rebuilt != null && rebuilt.items.size > 1 &&
                    activeLoadRequestId == requestId &&
                    _uiState.value.queue == null
                ) {
                    _uiState.update { state ->
                        state.copy(
                            queue = rebuilt,
                            currentRequest = state.currentRequest?.copy(queue = rebuilt),
                        )
                    }
                    episodeSiblingNamesFlow.value = EpisodeLoader.extractExtensionSiblingNames(rebuilt)
                    onQueueSelectionCommitted?.invoke(rebuilt.currentIndex, rebuilt)
                }
            }
        }
    }

    private fun cancelActiveEpisodeJobs() {
        cancelAutoNextCountdown()
        episodeSwitchDebounceJob?.cancel()
        episodeSwitchDebounceJob = null
        pendingDebouncedQueueIndex = null
        loadJob?.cancel()
        periodicSaveJob?.cancel()
        siblingSubJob?.cancel()
        siblingQueueBuildJob?.cancel()
        manualSubJob?.cancel()
        extensionAttachJob?.cancel()
    }

    private fun releaseActiveControllers(preservePortraitCollapse: Boolean = false) {
        val current = _uiState.value.controllers
        if (current.isNotEmpty()) {
            if (preservePortraitCollapse) {
                current.forEach { (extId, controller) ->
                    preservedPortraitCollapsedByExtId[extId] = controller.isPortraitCompanionCollapsed.value
                }
            }
            _uiState.update { it.copy(controllers = emptyMap()) }
            current.values.forEach { runCatching { it.release() } }
        }
    }

    override fun onCleared() {
        onQueueSelectionCommitted = null
        onRequestThumbnailCapture = null
        _playbackIntent.update { it.onForegroundChanged(false) }
        cancelActiveEpisodeJobs()
        toastClearJob?.cancel()
        releaseActiveControllers(preservePortraitCollapse = false)
        preservedPortraitCollapsedByExtId.clear()
        audioFocusController.abandonForPlayback()

        val loggerSnapshot = appLogger
        val finalState = engine.state.value

        engine.releaseAsync()
        progressCoordinator.submitFinalOnCleared(
            progressCoordinator.activeEpisode, engine.position.value, finalState.durationMs, finalState.eof, loggerSnapshot,
        )
        subtitleTrackCoordinator.closeTempFileSession()
    }

    internal companion object {
        const val EPISODE_SWITCH_DEBOUNCE_MS = 250L
        const val SIBLING_QUEUE_BUILD_TIMEOUT_MS = 3_000L
        const val AUTO_NEXT_COUNTDOWN_SECONDS = 5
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
