package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.AudioFocusController
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerMediaSessionController
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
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
                passthroughModeProvider = { latestSettings.playback.audioPassthroughMode },
                tvRefreshRateModeProvider = { latestSettings.playback.tvRefreshRateMode },
                hdrOverlayBrightnessProvider = { latestSettings.subtitle.hdrOverlayBrightness },
                enginePreferenceProvider = { latestSettings.playback.enginePreference },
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

    @Volatile private var isAudioDucked: Boolean = false
    @Volatile private var targetVolumePercent: Int = 100

    private fun applyEffectiveEngineVolume() {
        val effective = if (isAudioDucked) {
            (targetVolumePercent * AudioFocusController.DUCK_VOLUME_FACTOR).roundToInt().coerceAtLeast(1)
        } else {
            targetVolumePercent
        }
        engine.setVolume(effective)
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
        onDuckChanged = { ducked ->
            isAudioDucked = ducked
            applyEffectiveEngineVolume()
        },
        onAudioBecomingNoisy = {
            requestPause()
        },
    )

    private val mediaSessionController = PlayerMediaSessionController(
        context = appContext,
        onPlay = ::requestPlay,
        onPause = ::requestPause,
        onStop = {
            prepareForExit()
            onRequestExitFromMediaStop?.invoke()
        },
        onSkipToNext = ::selectNextEpisode,
        onSkipToPrevious = ::selectPreviousEpisode,
        onSeekTo = { pos -> performSeekTo(pos) },
        onSeekByDelta = { delta ->
            val dur = engine.state.value.durationMs
            val raw = (engine.position.value + delta).coerceAtLeast(0L)
            val target = if (dur > 0L) raw.coerceAtMost(dur) else raw
            performSeekTo(target)
        },
    )

    private val extensionMediaInfoFlow = MutableStateFlow<ExtensionMediaInfo?>(null)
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
    private var sleepTimerJob: Job? = null
    private var manualSubJob: Job? = null
    private var extensionAttachJob: Job? = null
    private var toastClearJob: Job? = null
    @Volatile private var pendingDebouncedQueueIndex: Int? = null

    var onQueueSelectionCommitted: ((index: Int, updatedQueue: PlaybackQueue) -> Unit)? = null
    var onRequestThumbnailCapture: ((recordKey: String, positionMs: Long, force: Boolean) -> Unit)? = null
    var onRequestExitFromMediaStop: (() -> Unit)? = null

    private fun syncMediaSessionState(force: Boolean = false) {
        val ui = _uiState.value
        val s = engine.state.value
        val title = ui.prepared?.playTitle?.takeIf { it.isNotBlank() }
            ?: ui.currentRequest?.title.orEmpty()
        if (title.isNotBlank() || s.durationMs > 0L) {
            mediaSessionController.updateMetadata(title, s.durationMs)
        }
        val queue = ui.queue
        val hasPrev = queue != null && queue.currentIndex > 0
        val hasNext = queue != null && queue.currentIndex < queue.items.lastIndex
        mediaSessionController.updatePlaybackState(
            state = s,
            positionMs = engine.position.value,
            hasPrevious = hasPrev,
            hasNext = hasNext,
            force = force,
        )
    }

    init {
        viewModelScope.launch {
            engine.position.collect { pos ->
                progressCoordinator.onPositionUpdate(pos)
                syncMediaSessionState(force = false)
            }
        }
        viewModelScope.launch {
            _seekEvents.collect { syncMediaSessionState(force = true) }
        }
        viewModelScope.launch {
            engine.mediaInfo.collect { info ->
                extensionMediaInfoFlow.value = info?.let {
                    ExtensionMediaInfo(
                        title = it.title,
                        containerFormat = it.containerFormat,
                        videoCodec = it.videoCodec,
                        audioCodec = it.audioCodec,
                        width = it.width,
                        height = it.height,
                        fps = it.fps,
                        durationMs = it.durationMs,
                        isHdr = it.hdrInfo?.isHDR == true,
                        isDolbyVision = it.hdrInfo?.isDolbyVision == true,
                    )
                }
            }
        }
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
                syncMediaSessionState(force = true)
                handleEofStateIfNeeded(state)
            }
        }
        viewModelScope.launch { engine.tracks.collect(::applyDefaultTrackSelectionIfNeeded) }
        viewModelScope.launch { engine.userMessages.collect(::showToast) }
    }

    private fun effectivePersistHistoryFor(request: PlayerLaunchRequest? = _uiState.value.currentRequest): Boolean =
        latestSettings.recordPlaybackHistory && request?.persistHistoryOverride != false

    /** 新宿主启动前同步等待旧播放宿主异步释放完成的挂起钩子（由 `ActivePlayerHostCoordinator` 注入）。 */
    var awaitPreviousHostRelease: (suspend () -> Unit)? = null

    /** 单集或队列末集自然播放完成且不自动连播时通知宿主（供 `ExternalPlayerActivity` `return_result` 回传）。 */
    var onTerminalPlaybackCompleted: (() -> Unit)? = null

    private fun mergeGlobalSettings(incoming: PlayerSessionSettings): PlayerSessionSettings {
        val prevGlobal = lastObservedGlobalSettings
        lastObservedGlobalSettings = incoming
        latestSettings = latestSettings.mergeGlobalUpdate(prevGlobal, incoming)
        progressCoordinator.recordHistoryEnabled = effectivePersistHistoryFor()
        return latestSettings
    }

    fun updateSettings(settings: PlayerSessionSettings, logger: AppLogger?) {
        val previous = latestSettings
        val effective = mergeGlobalSettings(settings)
        appLogger = logger
        _uiState.update { it.syncFromSettings(previous, effective) }
        subtitleTrackCoordinator.applySubtitleStyleUpdates(previous, effective, engine)
        if (previous.playback.audioVolumeBoostPercent != effective.playback.audioVolumeBoostPercent) {
            targetVolumePercent = effective.playback.audioVolumeBoostPercent.coerceIn(
                SettingBounds.VOLUME_BOOST_MIN_PERCENT,
                SettingBounds.VOLUME_BOOST_MAX_PERCENT,
            )
            applyEffectiveEngineVolume()
        }
        if (previous.playback.nightAudioDrc != effective.playback.nightAudioDrc) {
            engine.setNightAudioDrc(effective.playback.nightAudioDrc)
        }
        if (!engine.needsInit() &&
            (previous.logging.enableLogs != effective.logging.enableLogs ||
                previous.logging.logLevel != effective.logging.logLevel ||
                previous.playback.cacheSize != effective.playback.cacheSize ||
                previous.playback.audioOutput != effective.playback.audioOutput ||
                previous.playback.audioPassthroughMode != effective.playback.audioPassthroughMode ||
                previous.playback.hwdec != effective.playback.hwdec)
        ) {
            engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(effective))
        }
        if (effective.playback.playbackEndBehavior != PlaybackEndBehavior.AUTO_NEXT) {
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
        preserveExtensions: Boolean = false,
    ) {
        require(request.initialPositionMs >= 0L) { "Initial playback position cannot be negative" }
        if (settings !== latestSettings) mergeGlobalSettings(settings)
        if (!forceReload && _uiState.value.currentRequest == request) return

        val requestId = loadRequestSeq.incrementAndGet()
        activeLoadRequestId = requestId
        activeEngineOverride = engineOverride
        val keepActiveExtensions = preserveExtensions && _uiState.value.controllers.isNotEmpty()
        cancelActiveEpisodeJobs()
        subtitleTrackCoordinator.resetEpisodeTrackSelectionLatch()
        if (!keepActiveExtensions) {
            engine.resetPerEpisodeControlCaches()
            subtitleTrackCoordinator.clearEpisodeTempSubtitles()
        }

        val previousEpisode = progressCoordinator.activeEpisode
        val previousPos = engine.position.value
        val previousState = engine.state.value
        if (previousEpisode != null && !keepActiveExtensions) {
            if (effectivePersistHistoryFor()) {
                onRequestThumbnailCapture?.invoke(previousEpisode.recordKey, previousPos, true)
                PlayerExtensionHost.notifySessionEnded(
                    mediaKey = previousEpisode.recordKey,
                    positionMs = previousPos.coerceAtLeast(0L),
                    durationMs = previousState.durationMs.coerceAtLeast(0L),
                )
            }
            progressCoordinator.enqueueEpisodeSwitch(
                previousEpisode, previousPos, previousState.durationMs, previousState.eof, appLogger,
            )
        }
        progressCoordinator.recordHistoryEnabled = effectivePersistHistoryFor(request)
        _playbackIntent.update { it.onNewLoad(requestId) }

        loadJob = viewModelScope.launch {
            if (activeLoadRequestId != requestId) return@launch
            awaitPreviousHostRelease?.invoke()
            if (activeLoadRequestId != requestId) return@launch

            val preservedControllers = if (keepActiveExtensions) _uiState.value.controllers else emptyMap()
            val prevUi = _uiState.value
            if (!keepActiveExtensions) {
                releaseActiveControllers(preservePortraitCollapse = true)
                progressCoordinator.activateEpisode(null)
            }
            val hadNonZeroZoom = zoomThrottle.currentZoom != 0f
            if (!keepActiveExtensions) {
                zoomThrottle.reset()
            }
            _uiState.update {
                if (keepActiveExtensions) {
                    PlayerSessionUiState.forNewEpisode(
                        request = request,
                        requestId = requestId,
                        settings = latestSettings,
                        preservedToast = it.toastMessage,
                        sleepTimerMode = it.sleepTimerMode,
                        sleepTimerRemainingSec = it.sleepTimerRemainingSec,
                    ).copy(
                        controllers = preservedControllers,
                        subDelaySec = prevUi.subDelaySec,
                        audioDelayMs = prevUi.audioDelayMs,
                        videoAspectMode = prevUi.videoAspectMode,
                        activeVideoZoom = prevUi.activeVideoZoom,
                        activeSideDrawerExtId = prevUi.activeSideDrawerExtId,
                        selectedPortraitCompanionExtId = prevUi.selectedPortraitCompanionExtId,
                    )
                } else {
                    PlayerSessionUiState.forNewEpisode(
                        request = request,
                        requestId = requestId,
                        settings = latestSettings,
                        preservedToast = it.toastMessage,
                        sleepTimerMode = it.sleepTimerMode,
                        sleepTimerRemainingSec = it.sleepTimerRemainingSec,
                    )
                }
            }
            syncMediaSessionState(force = true)
            // 每集独立创建兄弟文件名流，杜绝跨集复用导致旧集补建队列串入新集
            val episodeSiblingNamesFlow = MutableStateFlow(EpisodeLoader.extractExtensionSiblingNames(request.queue))

            val startedEpisode = episodeLoader.executeEpisodePipeline(
                scope = viewModelScope,
                request = request,
                settings = latestSettings,
                hadNonZeroZoom = hadNonZeroZoom && !keepActiveExtensions,
                siblingFileNamesFlow = episodeSiblingNamesFlow.asStateFlow(),
                overlayBrightnessFlow = _overlayBrightness.asStateFlow(),
                mediaInfoFlow = extensionMediaInfoFlow.asStateFlow(),
                isRequestActive = { activeLoadRequestId == requestId },
                playbackSnapshotFlow = playbackSnapshotFlow.asStateFlow(),
                seekEvents = _seekEvents.asSharedFlow(),
                isTvDevice = isTvDevice,
                logger = appLogger,
                skipExtensionAttach = keepActiveExtensions,
                onPrepared = { prep ->
                    val extSession = io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
                        .get(prep.launchSessionToken)
                    val hasCallerAudio = extSession != null &&
                        extSession.externalAudioTracks.isNotEmpty() &&
                        extSession.matchesMainItem(prep.playUrl, prep.contentUri)
                    _uiState.update {
                        it.copy(
                            prepared = prep,
                            credentialError = null,
                            isPreparing = false,
                            userPickedAudio = it.userPickedAudio || hasCallerAudio,
                        )
                    }
                    targetVolumePercent = latestSettings.playback.audioVolumeBoostPercent.coerceIn(
                        SettingBounds.VOLUME_BOOST_MIN_PERCENT,
                        SettingBounds.VOLUME_BOOST_MAX_PERCENT,
                    )
                    applyEffectiveEngineVolume()
                    engine.setNightAudioDrc(latestSettings.playback.nightAudioDrc)
                    syncMediaSessionState(force = true)
                },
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
                        val formatted = formatTimeMs(targetMs)
                        showToast(
                            appContext.localizedStringOrFallback(
                                R.string.player_toast_resumed_from,
                                "Resumed from $formatted",
                                formatted,
                            ),
                        )
                    }
                },
                onSeekTo = ::performSeekTo,
                onShowToast = ::showToast,
                onPickLocalFile = { mimeTypes, cb -> _pickLocalFileRequests.tryEmit(PickLocalFileRequest(mimeTypes, cb)) },
                onReadActiveOrSiblingTextSubtitle = { prep, maxBytes ->
                    subtitleTrackCoordinator.readFirstSiblingTextSubtitle(
                        prepared = prep,
                        preference = latestSettings.subtitle.languagePreference,
                        maxBytes = maxBytes,
                        episodeGeneration = requestId,
                    )
                },
                onAttachGeneratedSubtitle = { displayName, format, content, asSecondary ->
                    val subFile = subtitleTrackCoordinator.writeGeneratedTextSubtitle(displayName, format, content)
                        ?: return@executeEpisodePipeline false
                    if (activeLoadRequestId != requestId) return@executeEpisodePipeline false
                    val extSource = ExternalSubtitleSource(
                        displayName = displayName,
                        localPath = subFile.absolutePath,
                    )
                    if (asSecondary) {
                        engine.setSecondarySubtitle(extSource)
                        _uiState.update { it.copy(secondarySubName = displayName) }
                    } else {
                        engine.addExternalSubtitle(extSource)
                        _uiState.update { it.copy(userPickedSubtitle = true) }
                    }
                    true
                },
                engineOverride = engineOverride,
                explicitResumeMs = explicitResumeMs ?: request.explicitStartPositionMs,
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
        val curReq = _uiState.value.currentRequest
        submitLaunchRequest(
            PlayerLaunchRequest.fromQueueItem(
                item = updatedQueue.items[index],
                updatedQueue = updatedQueue,
                launchSessionToken = curReq?.launchSessionToken,
                persistHistoryOverride = curReq?.persistHistoryOverride,
            ),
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
            showToast(
                appContext.localizedStringOrFallback(
                    R.string.player_toast_first_episode,
                    "Already at the first episode",
                ),
            )
            return
        }
        if (targetIndex > currentQueue.items.lastIndex) {
            showToast(
                appContext.localizedStringOrFallback(
                    R.string.player_toast_last_episode,
                    "Already at the last episode",
                ),
            )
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
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_switching_episode,
                "Switching to episode ${targetIndex + 1}/${optimisticQueue.items.size}",
                targetIndex + 1,
                optimisticQueue.items.size,
            ),
        )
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
            val curReq = _uiState.value.currentRequest
            submitLaunchRequest(
                PlayerLaunchRequest.fromQueueItem(
                    item = committedQueue.items[committedIndex],
                    updatedQueue = committedQueue,
                    launchSessionToken = curReq?.launchSessionToken,
                    persistHistoryOverride = curReq?.persistHistoryOverride,
                ),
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
        val label = if (targetKind == PlaybackEngineKind.MPV) {
            appContext.localizedStringOrFallback(R.string.player_engine_mpv_label, "Compatibility Engine (MPV)")
        } else {
            appContext.localizedStringOrFallback(R.string.player_engine_media3_label, "Media3 Engine")
        }
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_switching_engine,
                "Switching to $label for this session…",
                label,
            ),
        )
        submitLaunchRequest(
            request = req,
            settings = latestSettings,
            forceReload = true,
            engineOverride = override,
            explicitResumeMs = explicitResumeMs,
            preserveExtensions = true,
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
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { active ->
                onRequestThumbnailCapture?.invoke(active.recordKey, pos, true)
            }
        }
        if (!s.paused && s.status == PlaybackStatus.PLAYING) {
            engine.pause()
        }
        progressCoordinator.persistOnLifecycleStop(pos, s.durationMs, s.eof, appLogger)
    }

    fun onLifecycleStart() {
        _playbackIntent.update { it.onForegroundChanged(true) }
    }

    /** 在触发引擎异步释放前定格最后活跃集的有效位置、时长与完成状态（供外部 `return_result` 回传）。 */
    fun snapshotExitTelemetry(): Triple<Long, Long, Boolean> {
        val st = engine.state.value
        val ep = progressCoordinator.activeEpisode
        val dur = st.durationMs.takeIf { it > 0L } ?: ep?.lastValidDurationMs ?: 0L
        val rawPos = engine.position.value.takeIf { it > 0L } ?: ep?.lastValidPositionMs ?: 0L
        val completed = st.eof || st.status == PlaybackStatus.ENDED
        val pos = if (completed && dur > 0L) dur else rawPos
        return Triple(pos.coerceAtLeast(0L), dur.coerceAtLeast(0L), completed)
    }

    /**
     * 被新宿主抢占时当场同步摘除引擎、音频焦点、扩展会话并触发底层异步释放，
     * 返回释放完成信号供 `ActivePlayerHostCoordinator` 串行等待（杜绝双引擎并行导致 32 位电视 OOM）。
     */
    fun releaseImmediatelyForPreemption(): kotlinx.coroutines.Deferred<Unit> {
        prepareForExit()
        cancelActiveEpisodeJobs()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        releaseActiveControllers(preservePortraitCollapse = false)
        audioFocusController.abandonForPlayback()
        mediaSessionController.release()
        return engine.releaseAsync()
    }

    fun prepareForExit() {
        cancelAutoNextCountdown()
        cancelPendingEpisodeSwitchAndRollback()
        _playbackIntent.update { it.onForegroundChanged(false) }
        periodicSaveJob?.cancel()
        val finalState = engine.state.value
        val finalPos = engine.position.value
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { active ->
                onRequestThumbnailCapture?.invoke(active.recordKey, finalPos, true)
            }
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
        val modeLabel = appContext.localizedStringOrFallback(mode.labelRes, mode.fallbackLabel())
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_aspect_mode,
                "Aspect ratio: $modeLabel",
                modeLabel,
            ),
        )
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

    fun updateAudioVolumeBoostPercent(percent: Int) {
        val clamped = percent.coerceIn(
            SettingBounds.VOLUME_BOOST_MIN_PERCENT,
            SettingBounds.VOLUME_BOOST_MAX_PERCENT,
        )
        targetVolumePercent = clamped
        applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = clamped)) },
            { it.copy(audioVolumeBoostPercent = clamped) },
        ) {
            applyEffectiveEngineVolume()
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = clamped)) }
                }
            }
        }
    }

    fun updateNightAudioDrc(enabled: Boolean) =
        applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) },
            { it.copy(nightAudioDrc = enabled) },
        ) {
            engine.setNightAudioDrc(enabled)
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) }
                }
            }
        }

    fun seekToChapter(chapter: ChapterInfo) {
        performSeekTo(chapter.timeMs)
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_chapter_seek,
                "Chapter: ${chapter.title}",
                chapter.title,
            ),
        )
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
        if (latestSettings.playback.enginePreference != EnginePreference.AUTO ||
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
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_auto_fallback_mpv,
                "Switched automatically to Compatibility Engine",
            ),
        )
        submitLaunchRequest(
            request = req,
            settings = latestSettings,
            forceReload = true,
            engineOverride = SessionEngineOverride.ForceMpv(profile),
            explicitResumeMs = resumePos,
            preserveExtensions = true,
        )
    }

    fun selectHwdec(mode: String) =
        applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(hwdec = mode)) },
            { it.copy(currentHwdec = mode) },
        ) {
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(playback = it.playback.copy(hwdec = mode)) }
                }
            }
            if (activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(latestSettings))
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_hwdec_applied,
                        "Decoding mode applied (some changes take effect on next load)",
                    ),
                )
            } else {
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_hwdec_saved,
                        "Compatibility engine decoding mode saved",
                    ),
                )
            }
        }

    fun selectAudioOutput(ao: String) =
        applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(audioOutput = ao)) },
            { it.copy(currentAudioOutput = ao) },
        ) {
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(playback = it.playback.copy(audioOutput = ao)) }
                }
            }
            if (activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(latestSettings))
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_ao_applied,
                        "Audio output backend applied (fully takes effect on next load)",
                    ),
                )
            } else {
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_ao_saved,
                        "Compatibility engine audio output saved",
                    ),
                )
            }
        }

    fun updateSubScale(value: Float) {
        val clamped = value.coerceIn(SettingBounds.SUBTITLE_SCALE_MIN, SettingBounds.SUBTITLE_SCALE_MAX)
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(scale = clamped)) },
            { it.copy(subScale = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(scale = clamped)) }
                }
            }
        }
    }

    fun updateSubBorder(value: Float) {
        val clamped = value.coerceIn(SettingBounds.SUBTITLE_BORDER_MIN, SettingBounds.SUBTITLE_BORDER_MAX)
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) },
            { it.copy(subBorder = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) }
                }
            }
        }
    }

    fun updateSubBold(value: Boolean) =
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(bold = value)) },
            { it.copy(subBold = value) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(bold = value)) }
                }
            }
        }

    fun updateSubStyleOverride(mode: String) =
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) },
            { it.copy(subStyleOverride = mode) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) }
                }
            }
        }

    fun updateSubColor(hexColor: String) =
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(color = hexColor)) },
            { it.copy(subColor = hexColor) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(color = hexColor)) }
                }
            }
        }

    fun updateSubPosition(position: Int) {
        val clamped = position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(position = clamped)) },
            { it.copy(subPosition = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(position = clamped)) }
                }
            }
        }
    }

    fun updateSubBackgroundBox(enabled: Boolean) =
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(backgroundBox = enabled)) },
            { it.copy(subBackgroundBox = enabled) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(backgroundBox = enabled)) }
                }
            }
        }

    fun updateSecondarySubPosition(position: Int) {
        val clamped = position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(secondaryPosition = clamped)) },
            { it.copy(secondarySubPosition = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(secondaryPosition = clamped)) }
                }
            }
        }
    }

    fun updateSecondarySubScale(scale: Float) {
        val clamped = scale.coerceIn(
            SettingBounds.SECONDARY_SUBTITLE_SCALE_MIN,
            SettingBounds.SECONDARY_SUBTITLE_SCALE_MAX,
        )
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(secondaryScale = clamped)) },
            { it.copy(secondarySubScale = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(secondaryScale = clamped)) }
                }
            }
        }
    }

    fun clearSecondarySubtitle() {
        engine.setSecondarySubtitle(null)
        _uiState.update { it.copy(secondarySubName = null) }
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_toast_sec_sub_cleared,
                "Secondary subtitle off",
            ),
        )
    }

    fun updateHdrOverlayBrightness(value: Float) {
        val clamped = value.coerceIn(
            SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN,
            SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX,
        )
        applyRuntimeSetting(
            { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) },
            { it.copy(hdrOverlayBrightness = clamped) },
        ) {
            engine.applySubtitleStyle(latestSettings.toSubtitleStyleConfig())
            viewModelScope.launch {
                runCatching {
                    SettingsRepositoryProvider.get(appContext)
                        .update { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) }
                }
            }
        }
    }

    fun setSleepTimer(mode: SleepTimerMode) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        when (mode) {
            SleepTimerMode.OFF -> {
                _uiState.update { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_sleep_cancelled,
                        "Sleep timer cancelled",
                    ),
                )
            }
            SleepTimerMode.END_OF_EPISODE -> {
                _uiState.update { it.copy(sleepTimerMode = SleepTimerMode.END_OF_EPISODE, sleepTimerRemainingSec = null) }
                showToast(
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
                _uiState.update { it.copy(sleepTimerMode = mode, sleepTimerRemainingSec = totalSec) }
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_sleep_scheduled,
                        "Sleep timer: pausing in $minutes min",
                        minutes,
                    ),
                )
                sleepTimerJob = viewModelScope.launch {
                    for (rem in totalSec downTo 1) {
                        _uiState.update { it.copy(sleepTimerRemainingSec = rem) }
                        delay(1_000L)
                    }
                    sleepTimerJob = null
                    _uiState.update { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
                    requestPause()
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sleep_triggered,
                            "Sleep timer reached; playback paused",
                        ),
                    )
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

    internal fun showSeekToast(targetMs: Long) {
        val formatted = formatTimeMs(targetMs)
        showToast(
            appContext.localizedStringOrFallback(
                R.string.player_seek_to_label,
                "Seek to $formatted",
                formatted,
            ),
        )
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
                    subtitleTrackCoordinator.recordActiveExternalTextSubtitle(requestId, subFile.name, subFile.absolutePath)
                    _uiState.update { it.copy(userPickedSubtitle = true) }
                },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(
                        R.string.player_err_unable_to_read,
                        "Unable to read",
                    )
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sub_load_failed,
                            "Failed to load subtitle: $detail",
                            detail,
                        ),
                    )
                },
            )
        }
    }

    fun importExtensionExternalFile(uri: Uri, onUriSelected: (String) -> Unit) {
        viewModelScope.launch {
            subtitleTrackCoordinator.importExtensionExternalFile(uri).fold(
                onSuccess = { onUriSelected(it.absolutePath) },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(
                        R.string.player_err_unknown,
                        "Unknown error",
                    )
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_file_read_failed,
                            "Failed to read file: $detail",
                            detail,
                        ),
                    )
                },
            )
        }
    }

    fun openSiblingSubtitlePicker(onOpened: () -> Unit = {}) {
        val prepared = _uiState.value.prepared ?: return
        viewModelScope.launch {
            val subs = subtitleTrackCoordinator.listAllSiblingSubtitles(prepared)
            if (subs.isEmpty()) {
                showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_no_sibling_subs,
                        "No subtitle files found in this folder",
                    ),
                )
            } else {
                _uiState.update {
                    it.copy(
                        siblingSubs = subs,
                        showSiblingSubDialog = true,
                        siblingSubDialogForSecondary = false,
                    )
                }
                onOpened()
            }
        }
    }

    fun openSecondarySiblingSubtitlePicker(
        onOpened: () -> Unit = {},
        onFallbackLocalPicker: (() -> Unit)? = null,
    ) {
        val prepared = _uiState.value.prepared
        if (prepared == null) {
            onFallbackLocalPicker?.invoke()
            return
        }
        viewModelScope.launch {
            val subs = subtitleTrackCoordinator.listAllSiblingSubtitles(prepared).filter { candidate ->
                candidate.displayName.substringAfterLast('.', "").lowercase() in SECONDARY_TEXT_SUBTITLE_EXTENSIONS
            }
            if (subs.isEmpty()) {
                if (onFallbackLocalPicker != null) {
                    onOpened()
                    onFallbackLocalPicker()
                } else {
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_no_sibling_sec_subs,
                            "No text subtitle files (.srt/.vtt/.ass/.ssa) found in this folder",
                        ),
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        siblingSubs = subs,
                        showSiblingSubDialog = true,
                        siblingSubDialogForSecondary = true,
                    )
                }
                onOpened()
            }
        }
    }

    fun selectSiblingSubtitle(picked: SiblingSubtitleLoader.Candidate) {
        val isSecondary = _uiState.value.siblingSubDialogForSecondary
        _uiState.update { it.copy(showSiblingSubDialog = false, siblingSubDialogForSecondary = false) }
        val requestId = activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = viewModelScope.launch {
            val source = subtitleTrackCoordinator.buildExternalSubtitleSource(picked) ?: run {
                if (activeLoadRequestId == requestId) {
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sub_load_failed,
                            "Failed to load subtitle: ${picked.displayName}",
                            picked.displayName,
                        ),
                    )
                }
                return@launch
            }
            if (activeLoadRequestId != requestId) return@launch
            if (isSecondary) {
                engine.setSecondarySubtitle(source)
                _uiState.update { it.copy(secondarySubName = picked.displayName) }
            } else {
                engine.addExternalSubtitle(source)
                subtitleTrackCoordinator.recordActiveExternalTextSubtitle(requestId, source.displayName, source.localPath)
                _uiState.update { it.copy(userPickedSubtitle = true) }
            }
        }
    }

    fun importSecondaryExternalSubtitle(uri: Uri) {
        val requestId = activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = viewModelScope.launch {
            subtitleTrackCoordinator.importSecondarySubtitle(uri).fold(
                onSuccess = { (subFile, displayName) ->
                    if (activeLoadRequestId != requestId) return@fold
                    engine.setSecondarySubtitle(
                        ExternalSubtitleSource(
                            displayName = displayName,
                            localPath = subFile.absolutePath,
                        ),
                    )
                    _uiState.update { it.copy(secondarySubName = displayName) }
                },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(
                        R.string.player_err_unable_to_read,
                        "Unable to read",
                    )
                    showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sec_sub_load_failed,
                            "Failed to load secondary subtitle: $detail",
                            detail,
                        ),
                    )
                },
            )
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
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { ep ->
                PlayerExtensionHost.notifyPlaybackCompleted(
                    mediaKey = ep.recordKey,
                    durationMs = state.durationMs.coerceAtLeast(0L),
                )
            }
        }
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
        if (_uiState.value.sleepTimerMode == SleepTimerMode.END_OF_EPISODE) {
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            _uiState.update { it.copy(sleepTimerMode = SleepTimerMode.OFF, sleepTimerRemainingSec = null) }
            showToast(
                appContext.localizedStringOrFallback(
                    R.string.player_toast_sleep_ep_done,
                    "Episode finished; sleep timer paused playback",
                ),
            )
            return
        }
        val queue = _uiState.value.queue
        val nextIndex = queue?.let { it.currentIndex + 1 }?.takeIf { it in queue.items.indices }
        if (latestSettings.playback.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT && nextIndex != null) {
            val nextTitle = queue.items[nextIndex].title
            startAutoNextCountdown(currentLoadId, nextIndex, nextTitle)
        } else {
            onTerminalPlaybackCompleted?.invoke()
        }
    }

    private fun startAutoNextCountdown(loadId: Long, nextIndex: Int, nextTitle: String) {
        autoNextCountdownJob?.cancel()
        autoNextCountdownJob = viewModelScope.launch {
            for (sec in AUTO_NEXT_COUNTDOWN_SECONDS downTo 1) {
                if (activeLoadRequestId != loadId || latestSettings.playback.playbackEndBehavior != PlaybackEndBehavior.AUTO_NEXT) {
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
            if (activeLoadRequestId == loadId && latestSettings.playback.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT) {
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
            val mountedCallerSubs = subtitleTrackCoordinator.mountCallerExternalSubtitles(
                prepared = prepared,
                episodeGeneration = requestId,
                isRequestActive = { activeLoadRequestId == requestId },
                engine = engine,
                isUserPickedSubtitle = { _uiState.value.userPickedSubtitle },
            )
            if (mountedCallerSubs && activeLoadRequestId == requestId) {
                _uiState.update { it.copy(userPickedSubtitle = true) }
                return@launch
            }
            subtitleTrackCoordinator.autoLoadSiblingSubtitleIfNeeded(
                prepared = prepared,
                episodeGeneration = requestId,
                settings = latestSettings,
                isRequestActive = { activeLoadRequestId == requestId },
                engine = engine,
                isUserPickedSubtitle = { _uiState.value.userPickedSubtitle },
            )
        }
        // 「继续观看」或外部直达缺队列时，严格在首帧与续播后异步补建同目录剧集队列（3s 超时，绝不阻塞起播）
        if (_uiState.value.queue == null) {
            siblingQueueBuildJob?.cancel()
            siblingQueueBuildJob = viewModelScope.launch {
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
                val rebuilt = withTimeoutOrNull(SIBLING_QUEUE_BUILD_TIMEOUT_MS) {
                    runSuspendCatching {
                        provider.buildSiblingQueue(
                            context = appContext,
                            media = siblingCtx,
                            fallbackMedia = fallbackMedia,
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
                    syncMediaSessionState(force = true)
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
        onRequestExitFromMediaStop = null
        awaitPreviousHostRelease = null
        onTerminalPlaybackCompleted = null
        _playbackIntent.update { it.onForegroundChanged(false) }
        cancelActiveEpisodeJobs()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        toastClearJob?.cancel()
        releaseActiveControllers(preservePortraitCollapse = false)
        preservedPortraitCollapsedByExtId.clear()
        audioFocusController.abandonForPlayback()
        mediaSessionController.release()

        val loggerSnapshot = appLogger
        val finalState = engine.state.value
        val finalPos = engine.position.value
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { ep ->
                PlayerExtensionHost.notifySessionEnded(
                    mediaKey = ep.recordKey,
                    positionMs = finalPos.coerceAtLeast(0L),
                    durationMs = finalState.durationMs.coerceAtLeast(0L),
                )
            }
        }

        engine.releaseAsync()
        progressCoordinator.submitFinalOnCleared(
            progressCoordinator.activeEpisode, finalPos, finalState.durationMs, finalState.eof, loggerSnapshot,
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
