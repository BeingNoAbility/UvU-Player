package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine
import io.github.beingnoability.uvuplayer.core.media3.RuntimeIncompatibleTrack
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.AudioFocusController
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerMediaSessionController
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SkipSegment
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.Deferred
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * 统一播放会话协调器 ViewModel（非对称双核终局架构）：
 * - 持有 [SwitchablePlaybackEngine]（默认惰性创建 `Media3PlayerEngine`，按需惰性创建瘦身 `MpvPlayerEngine`）；
 * - 播前轻探测路由、设置持久化与剧集/定时调度分别委派给 [EpisodeLoader]、[PlayerSessionSettingActions]、[PlayerSessionQueueAndTimer]；
 * - `_uiState`、`_playbackIntent`、`activeLoadRequestId` 严格由本类单点写入。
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
                onCompatibilityFallbackRequired = { signal, loadStillAwaitingTerminal ->
                    handleMedia3RuntimeFallback(signal, loadStillAwaitingTerminal)
                },
            )
        },
        createMpv = {
            MpvPlayerEngine(appContext.applicationContext, platformInfo, appLogger)
        },
        initialKind = PlaybackEngineKind.MEDIA3,
    )

    private val episodeLoader: EpisodeLoader = EpisodeLoader(
        appContext, engine, platformInfo, progressCoordinator,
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
    private val extensionMediaInfoFlow = MutableStateFlow<ExtensionMediaInfo?>(null)
    private val loadRequestSeq = AtomicLong(0L)
    private val launchSessionSeq = AtomicLong(0L)
    @Volatile private var activeLoadRequestId: Long = 0L
    @Volatile private var eofHandledForLoadId: Long = -1L
    @Volatile private var isAudioDucked: Boolean = false
    @Volatile private var targetVolumePercent: Int = 100
    @Volatile var settledPortraitLayoutGen: Long = -1L
        private set
    private val preservedPortraitCollapsedByExtId = mutableMapOf<String, Boolean>()

    fun markPortraitLayoutSettled(launchSessionGen: Long) {
        if (launchSessionGen > settledPortraitLayoutGen) settledPortraitLayoutGen = launchSessionGen
    }

    private var loadJob: Job? = null
    private var periodicSaveJob: Job? = null
    private var extensionAttachJob: Job? = null
    private var toastClearJob: Job? = null

    var onQueueSelectionCommitted: ((index: Int, updatedQueue: PlaybackQueue) -> Unit)? = null
    var onRequestThumbnailCapture: ((recordKey: String, positionMs: Long, force: Boolean) -> Unit)? = null
    var onRequestExitFromMediaStop: (() -> Unit)? = null
    var awaitPreviousHostRelease: (suspend () -> Unit)? = null
    var onTerminalPlaybackCompleted: (() -> Unit)? = null

    private val sessionHostBridge = object : SessionSettingHost, QueueAndTimerHost, BingeAndLoopHost {
        override val latestSettings: PlayerSessionSettings get() = this@PlayerSessionViewModel.latestSettings
        override val currentUiState: PlayerSessionUiState get() = _uiState.value
        override val activeLoadRequestId: Long get() = this@PlayerSessionViewModel.activeLoadRequestId
        override fun effectivePersistHistory(): Boolean = this@PlayerSessionViewModel.effectivePersistHistoryFor()
        override fun hasNextEpisode(): Boolean = queueAndTimer.hasNextEpisode()
        override fun resolveNextEpisodeIndex(): Int? = queueAndTimer.peekNextAutoIndex()
        override fun applyRuntimeSetting(
            settingsTransform: (PlayerSessionSettings) -> PlayerSessionSettings,
            uiTransform: (PlayerSessionUiState) -> PlayerSessionUiState,
            afterStateUpdated: () -> Unit,
        ) {
            this@PlayerSessionViewModel.latestSettings = settingsTransform(this@PlayerSessionViewModel.latestSettings)
            _uiState.update(uiTransform)
            afterStateUpdated()
        }
        override fun updateUiState(transform: (PlayerSessionUiState) -> PlayerSessionUiState) = _uiState.update(transform)
        override fun updateRuntimeSettings(transform: (PlayerSessionSettings) -> PlayerSessionSettings) {
            this@PlayerSessionViewModel.latestSettings = transform(this@PlayerSessionViewModel.latestSettings)
        }
        override fun setTargetVolumeAndApply(percent: Int) {
            targetVolumePercent = percent
            applyEffectiveEngineVolume()
        }
        override fun showToast(message: String) = this@PlayerSessionViewModel.showToast(message)
        override fun requestPlay() = this@PlayerSessionViewModel.requestPlay()
        override fun requestPause() = this@PlayerSessionViewModel.requestPause()
        override fun performSeekTo(targetMs: Long, exact: Boolean) = this@PlayerSessionViewModel.performSeekTo(targetMs, exact)
        override fun performInternalSeekTo(targetMs: Long) = this@PlayerSessionViewModel.performInternalSeekTo(targetMs)
        override fun selectQueueIndexImmediate(index: Int) = queueAndTimer.selectQueueIndex(index, isAutoAdvance = true)
        override fun onFolderAspectModeChanged(mode: VideoAspectMode) { bingeAndLoop.persistFolderAspectMode(mode) }
        override fun onFolderSubDelayChanged(delayMs: Int) { bingeAndLoop.persistFolderSubDelayMs(delayMs) }
        override fun syncMediaSessionState(force: Boolean) = this@PlayerSessionViewModel.syncMediaSessionState(force)
        override fun onQueueSelectionCommitted(index: Int, updatedQueue: PlaybackQueue) {
            this@PlayerSessionViewModel.onQueueSelectionCommitted?.invoke(index, updatedQueue)
        }
        override fun launchQueueIndex(request: PlayerLaunchRequest) {
            submitLaunchRequest(request, this@PlayerSessionViewModel.latestSettings, forceReload = true)
        }
        override fun onTerminalPlaybackCompleted() {
            this@PlayerSessionViewModel.onTerminalPlaybackCompleted?.invoke()
        }
        override fun refreshSiblingSubtitlesForEpisode(requestId: Long, prepared: PreparedEpisodeInfo) =
            settingActions.launchAutoSubtitlesForEpisode(requestId, prepared)
    }

    private val settingActions: PlayerSessionSettingActions = PlayerSessionSettingActions(
        appContext, viewModelScope, engine, episodeLoader, subtitleTrackCoordinator, sessionHostBridge,
    )
    private val queueAndTimer: PlayerSessionQueueAndTimer = PlayerSessionQueueAndTimer(
        appContext, viewModelScope, subtitleTrackCoordinator, sessionHostBridge,
    )
    private val bingeAndLoop: PlayerBingeAndLoopCoordinator = PlayerBingeAndLoopCoordinator(
        appContext, viewModelScope, engine, sessionHostBridge,
    )

    internal val audioFocusController = AudioFocusController(
        context = appContext,
        logger = initialLogger,
        onRequestPause = { permanent ->
            _playbackIntent.update { if (permanent) it.onAudioFocusPermanentLoss() else it.onAudioFocusTransientLoss() }
            engine.pause()
        },
        onRequestResume = { _playbackIntent.update { it.onAudioFocusGain() } },
        onDuckChanged = { ducked ->
            isAudioDucked = ducked
            applyEffectiveEngineVolume()
        },
        onAudioBecomingNoisy = { requestPause() },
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
            performSeekTo(if (dur > 0L) raw.coerceAtMost(dur) else raw)
        },
    )

    init {
        startEngineCollectors()
    }

    private fun startEngineCollectors() {
        viewModelScope.launch {
            engine.position.collect { pos ->
                progressCoordinator.onPositionUpdate(pos)
                bingeAndLoop.onPositionTick(pos)
                syncMediaSessionState(force = false)
            }
        }
        viewModelScope.launch { engine.chapters.collect { bingeAndLoop.onPositionTick(engine.position.value) } }
        viewModelScope.launch { _seekEvents.collect { syncMediaSessionState(force = true) } }
        viewModelScope.launch {
            engine.mediaInfo.collect { info ->
                extensionMediaInfoFlow.value = info?.let {
                    ExtensionMediaInfo(
                        title = it.title, containerFormat = it.containerFormat, videoCodec = it.videoCodec,
                        audioCodec = it.audioCodec, width = it.width, height = it.height, fps = it.fps,
                        durationMs = it.durationMs, isHdr = it.hdrInfo?.isHDR == true,
                        isDolbyVision = it.hdrInfo?.isDolbyVision == true,
                    )
                }
            }
        }
        viewModelScope.launch {
            engine.surfaceAttached.collect { attached -> _playbackIntent.update { it.onSurfaceAttachedChanged(attached) } }
        }
        viewModelScope.launch {
            combine(_playbackIntent, engine.state, ::reconcile).collect { action ->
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
                    isPaused = state.paused, isBuffering = state.buffering,
                    durationMs = state.durationMs, speed = state.rate,
                )
                if (!state.paused && state.status != PlaybackStatus.ENDED && state.status != PlaybackStatus.ERROR) {
                    audioFocusController.requestForPlayback()
                } else if (!audioFocusController.pausedByAudioFocusLoss) {
                    audioFocusController.abandonForPlayback()
                }
                syncMediaSessionState(force = true)
                bingeAndLoop.onPositionTick(engine.position.value)
                handleEofStateIfNeeded(state)
            }
        }
        viewModelScope.launch { engine.tracks.collect(::applyDefaultTrackSelectionIfNeeded) }
        viewModelScope.launch { engine.userMessages.collect(::showToast) }
    }

    fun updateEffectiveOverlayBrightness(value: Float) {
        val clamped = value.coerceIn(0.4f, 1.0f)
        if (_overlayBrightness.value != clamped) _overlayBrightness.value = clamped
    }

    private fun applyEffectiveEngineVolume() {
        val effective = if (isAudioDucked) {
            (targetVolumePercent * AudioFocusController.DUCK_VOLUME_FACTOR).roundToInt().coerceAtLeast(1)
        } else {
            targetVolumePercent
        }
        engine.setVolume(effective)
    }

    private fun syncMediaSessionState(force: Boolean = false) {
        val ui = _uiState.value
        val s = engine.state.value
        val title = ui.prepared?.playTitle?.takeIf { it.isNotBlank() } ?: ui.currentRequest?.title.orEmpty()
        if (title.isNotBlank() || s.durationMs > 0L) mediaSessionController.updateMetadata(title, s.durationMs)
        mediaSessionController.updatePlaybackState(
            state = s,
            positionMs = engine.position.value,
            hasPrevious = ui.hasPreviousEpisode,
            hasNext = ui.hasNextEpisode,
            force = force,
        )
    }

    private fun effectivePersistHistoryFor(request: PlayerLaunchRequest? = _uiState.value.currentRequest): Boolean =
        latestSettings.recordPlaybackHistory && request?.persistHistoryOverride != false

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
        settingActions.applyGlobalSettingsDiff(previous, effective)
        if (previous.playback.playbackEndBehavior != effective.playback.playbackEndBehavior) {
            queueAndTimer.onPlaybackEndBehaviorChanged(effective.playback.playbackEndBehavior)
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
        isNewHostLaunch: Boolean = false,
    ) {
        require(request.initialPositionMs >= 0L) { "Initial playback position cannot be negative" }
        if (settings !== latestSettings) mergeGlobalSettings(settings)
        if (!forceReload && _uiState.value.currentRequest == request) return

        val requestId = loadRequestSeq.incrementAndGet()
        activeLoadRequestId = requestId
        activeEngineOverride = engineOverride
        val keepActiveExtensions = preserveExtensions && _uiState.value.controllers.isNotEmpty()
        val launchGen = if (isNewHostLaunch || launchSessionSeq.get() == 0L) {
            if (isNewHostLaunch && !keepActiveExtensions) preservedPortraitCollapsedByExtId.clear()
            launchSessionSeq.incrementAndGet()
        } else {
            launchSessionSeq.get()
        }
        finalizePreviousEpisodeForNewLoad(request, requestId, keepActiveExtensions)

        loadJob = viewModelScope.launch {
            if (activeLoadRequestId != requestId) return@launch
            awaitPreviousHostRelease?.invoke()
            if (activeLoadRequestId != requestId) return@launch

            val hadNonZeroZoom = resetStateForIncomingEpisode(
                request, requestId, keepActiveExtensions, launchGen, preservePortraitCollapse = !isNewHostLaunch,
            )
            val episodeSiblingNamesFlow = MutableStateFlow(EpisodeLoader.extractExtensionSiblingNames(request.queue))
            val startedEpisode = episodeLoader.executeEpisodePipeline(
                scope = viewModelScope,
                request = request,
                settings = latestSettings,
                flows = EpisodePipelineFlows(
                    siblingFileNamesFlow = episodeSiblingNamesFlow.asStateFlow(),
                    overlayBrightnessFlow = _overlayBrightness.asStateFlow(),
                    mediaInfoFlow = extensionMediaInfoFlow.asStateFlow(),
                    playbackSnapshotFlow = playbackSnapshotFlow.asStateFlow(),
                    seekEvents = _seekEvents.asSharedFlow(),
                ),
                options = EpisodePipelineOptions(
                    hadNonZeroZoom = hadNonZeroZoom && !keepActiveExtensions,
                    isTvDevice = isTvDevice,
                    logger = appLogger,
                    skipExtensionAttach = keepActiveExtensions,
                    engineOverride = engineOverride,
                    explicitResumeMs = explicitResumeMs ?: request.explicitStartPositionMs,
                ),
                isRequestActive = { activeLoadRequestId == requestId },
                callbacks = buildEpisodePipelineCallbacks(requestId),
            )
            if (startedEpisode != null && activeLoadRequestId == requestId) {
                startPostResumeTasks(requestId, startedEpisode.first, startedEpisode.second, episodeSiblingNamesFlow)
            }
        }
    }

    private fun finalizePreviousEpisodeForNewLoad(
        request: PlayerLaunchRequest,
        requestId: Long,
        keepActiveExtensions: Boolean,
    ) {
        cancelActiveEpisodeJobs()
        subtitleTrackCoordinator.resetEpisodeTrackSelectionLatch()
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
        if (!keepActiveExtensions) {
            engine.resetPerEpisodeControlCaches()
            subtitleTrackCoordinator.clearEpisodeTempSubtitles()
        }
        progressCoordinator.recordHistoryEnabled = effectivePersistHistoryFor(request)
        bingeAndLoop.onNewEpisode(requestId, keepActiveExtensions)
        _playbackIntent.update { it.onNewLoad(requestId) }
    }

    private fun resetStateForIncomingEpisode(
        request: PlayerLaunchRequest,
        requestId: Long,
        keepActiveExtensions: Boolean,
        launchSessionGen: Long,
        preservePortraitCollapse: Boolean,
    ): Boolean {
        val preservedControllers = if (keepActiveExtensions) _uiState.value.controllers else emptyMap()
        val prevUi = _uiState.value
        if (!keepActiveExtensions) {
            releaseActiveControllers(preservePortraitCollapse = preservePortraitCollapse)
            progressCoordinator.activateEpisode(null)
        }
        val hadNonZeroZoom = settingActions.hasNonZeroZoom
        if (!keepActiveExtensions) settingActions.resetZoomThrottle()
        _uiState.update { current ->
            val base = PlayerSessionUiState.forNewEpisode(
                request = request, requestId = requestId, settings = latestSettings,
                preservedToast = current.toastMessage, sleepTimerMode = current.sleepTimerMode,
                sleepTimerRemainingSec = current.sleepTimerRemainingSec,
                launchSessionGeneration = launchSessionGen,
                preservedPortraitCollapsedByExtId = preservedPortraitCollapsedByExtId.toMap(),
            )
            if (keepActiveExtensions) {
                base.copy(
                    controllers = preservedControllers, subDelaySec = prevUi.subDelaySec,
                    audioDelayMs = prevUi.audioDelayMs, videoAspectMode = prevUi.videoAspectMode,
                    activeVideoZoom = prevUi.activeVideoZoom, activeSideDrawerExtId = prevUi.activeSideDrawerExtId,
                    selectedPortraitCompanionExtId = prevUi.selectedPortraitCompanionExtId,
                    abLoopState = prevUi.abLoopState, folderPrefs = prevUi.folderPrefs,
                    canPersistFolderPrefs = prevUi.canPersistFolderPrefs,
                )
            } else {
                base
            }
        }
        queueAndTimer.syncQueueNavigationState(request.queue)
        syncMediaSessionState(force = true)
        return hadNonZeroZoom
    }

    private fun buildEpisodePipelineCallbacks(requestId: Long): EpisodePipelineCallbacks = EpisodePipelineCallbacks(
        onPrepared = { prep ->
            val extSession = ExternalLaunchSessionRegistry.get(prep.launchSessionToken)
            val hasCallerAudio = extSession != null &&
                extSession.externalAudioTracks.isNotEmpty() &&
                extSession.matchesMainItem(prep.playUrl, prep.contentUri)
            _uiState.update {
                it.copy(
                    prepared = prep, credentialError = null, isPreparing = false,
                    userPickedAudio = it.userPickedAudio || hasCallerAudio,
                )
            }
            targetVolumePercent = latestSettings.playback.audioVolumeBoostPercent.coerceIn(
                SettingBounds.VOLUME_BOOST_MIN_PERCENT, SettingBounds.VOLUME_BOOST_MAX_PERCENT,
            )
            applyEffectiveEngineVolume()
            engine.setNightAudioDrc(latestSettings.playback.nightAudioDrc)
            engine.setStereoDownmixMode(latestSettings.playback.stereoDownmixMode)
            bingeAndLoop.onEpisodePrepared(requestId, prep)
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
                showToast(appContext.localizedStringOrFallback(R.string.player_toast_resumed_from, "Resumed from $formatted", formatted))
            }
            bingeAndLoop.onPositionTick(targetMs ?: engine.position.value)
        },
        onSeekTo = ::performSeekTo,
        onShowToast = ::showToast,
        onPickLocalFile = { mimeTypes, cb -> _pickLocalFileRequests.tryEmit(PickLocalFileRequest(mimeTypes, cb)) },
        onReadActiveOrSiblingTextSubtitle = { prep, maxBytes ->
            settingActions.readActiveOrSiblingTextSubtitle(prep, maxBytes, requestId)
        },
        onAttachGeneratedSubtitle = { displayName, format, content, asSecondary ->
            settingActions.attachGeneratedSubtitle(requestId, displayName, format, content, asSecondary)
        },
    )

    fun selectQueueIndex(index: Int) = queueAndTimer.selectQueueIndex(index)
    fun selectPreviousEpisode() = queueAndTimer.stepEpisode(-1)
    fun selectNextEpisode() = queueAndTimer.stepEpisode(1)
    fun authorizeExternalLocalFolder(treeUri: Uri) = queueAndTimer.authorizeExternalLocalFolder(treeUri)

    fun retryCurrentPlayback() {
        queueAndTimer.cancelAutoNextCountdown()
        queueAndTimer.cancelPendingEpisodeSwitchAndRollback()
        _uiState.value.currentRequest?.let { req ->
            submitLaunchRequest(req.copy(queue = _uiState.value.queue ?: req.queue), latestSettings, forceReload = true)
        }
    }

    /** 单次会话双向切换播放内核（Media3 <-> MPV），不篡改全局默认设置。 */
    fun switchSessionEngine(targetKind: PlaybackEngineKind, fromErrorOverlay: Boolean = false) {
        queueAndTimer.cancelAutoNextCountdown()
        queueAndTimer.cancelPendingEpisodeSwitchAndRollback()
        val rawReq = _uiState.value.currentRequest ?: return
        val req = rawReq.copy(queue = _uiState.value.queue ?: rawReq.queue)
        val override = resolveSessionEngineSwitchOverride(targetKind, mediaInfo.value, platformInfo.hdrCapabilities.canDecodeDv5Hardware)
        val explicitResumeMs = if (fromErrorOverlay) null else engine.position.value.coerceAtLeast(0L)
        val label = if (targetKind == PlaybackEngineKind.MPV) {
            appContext.localizedStringOrFallback(R.string.player_engine_mpv_label, "Compatibility Engine (MPV)")
        } else {
            appContext.localizedStringOrFallback(R.string.player_engine_media3_label, "Media3 Engine")
        }
        showToast(appContext.localizedStringOrFallback(R.string.player_toast_switching_engine, "Switching to $label for this session…", label))
        submitLaunchRequest(
            request = req, settings = latestSettings, forceReload = true,
            engineOverride = override, explicitResumeMs = explicitResumeMs, preserveExtensions = true,
        )
    }

    fun requestPlay() {
        queueAndTimer.cancelAutoNextCountdown()
        _playbackIntent.update { it.onUserPlay() }
        if (_playbackIntent.value.shouldPlay) engine.play()
    }

    fun requestPause() {
        queueAndTimer.cancelAutoNextCountdown()
        audioFocusController.abandonForPlayback()
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
    }

    fun performSeekTo(targetMs: Long, exact: Boolean = true) {
        queueAndTimer.cancelAutoNextCountdown()
        val duration = engine.state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        engine.seekTo(clamped, exact = exact)
        _seekEvents.tryEmit(clamped)
        bingeAndLoop.onUserSeek(clamped)
    }

    private fun performInternalSeekTo(targetMs: Long) {
        val duration = engine.state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        engine.seekTo(clamped, exact = true)
        _seekEvents.tryEmit(clamped)
    }

    fun onLifecycleStop() {
        queueAndTimer.cancelAutoNextCountdown()
        queueAndTimer.cancelPendingEpisodeSwitchAndRollback()
        _playbackIntent.update { it.onForegroundChanged(false) }
        val s = engine.state.value
        val pos = engine.position.value
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { onRequestThumbnailCapture?.invoke(it.recordKey, pos, true) }
        }
        if (!s.paused && s.status == PlaybackStatus.PLAYING) engine.pause()
        progressCoordinator.persistOnLifecycleStop(pos, s.durationMs, s.eof, appLogger)
    }

    fun onLifecycleStart() = _playbackIntent.update { it.onForegroundChanged(true) }

    fun snapshotExitTelemetry(): Triple<Long, Long, Boolean> {
        val st = engine.state.value
        val ep = progressCoordinator.activeEpisode
        val dur = st.durationMs.takeIf { it > 0L } ?: ep?.lastValidDurationMs ?: 0L
        val rawPos = engine.position.value.takeIf { it > 0L } ?: ep?.lastValidPositionMs ?: 0L
        val completed = st.eof || st.status == PlaybackStatus.ENDED
        val pos = if (completed && dur > 0L) dur else rawPos
        return Triple(pos.coerceAtLeast(0L), dur.coerceAtLeast(0L), completed)
    }

    fun releaseImmediatelyForPreemption(): Deferred<Unit> {
        prepareForExit()
        cancelActiveEpisodeJobs()
        queueAndTimer.cancelSleepTimer()
        releaseActiveControllers(preservePortraitCollapse = false)
        audioFocusController.abandonForPlayback()
        mediaSessionController.release()
        return engine.releaseAsync()
    }

    fun prepareForExit() {
        queueAndTimer.cancelAutoNextCountdown()
        queueAndTimer.cancelPendingEpisodeSwitchAndRollback()
        _playbackIntent.update { it.onForegroundChanged(false) }
        periodicSaveJob?.cancel()
        val finalState = engine.state.value
        val finalPos = engine.position.value
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { onRequestThumbnailCapture?.invoke(it.recordKey, finalPos, true) }
        }
        if (!finalState.paused && finalState.status == PlaybackStatus.PLAYING) engine.pause()
        progressCoordinator.submitFinalOnCleared(
            progressCoordinator.activeEpisode, finalPos, finalState.durationMs, finalState.eof, appLogger,
        )
    }

    fun applyPinchZoomFactor(zoomFactor: Float) = settingActions.applyPinchZoomFactor(zoomFactor)
    fun finishPinchZoom() = settingActions.finishPinchZoom()
    fun resetPinchZoom() = settingActions.resetPinchZoom()
    fun selectVideoAspectMode(mode: VideoAspectMode) = settingActions.selectVideoAspectMode(mode)
    fun adjustSubDelay(deltaSec: Double) = settingActions.adjustSubDelay(deltaSec)
    fun resetSubDelay() = settingActions.resetSubDelay()
    fun adjustAudioDelayMs(deltaMs: Long) = settingActions.adjustAudioDelayMs(deltaMs)
    fun resetAudioDelayMs() = settingActions.resetAudioDelayMs()
    fun updateAudioVolumeBoostPercent(percent: Int) = settingActions.updateAudioVolumeBoostPercent(percent)
    fun updateNightAudioDrc(enabled: Boolean) = settingActions.updateNightAudioDrc(enabled)
    fun updateStereoDownmixMode(mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) =
        settingActions.updateStereoDownmixMode(mode)
    fun selectHwdec(mode: String) = settingActions.selectHwdec(mode)
    fun selectAudioOutput(ao: String) = settingActions.selectAudioOutput(ao)
    fun updateSubScale(value: Float) = settingActions.updateSubScale(value)
    fun updateSubBorder(value: Float) = settingActions.updateSubBorder(value)
    fun updateSubBold(value: Boolean) = settingActions.updateSubBold(value)
    fun updateSubStyleOverride(mode: String) = settingActions.updateSubStyleOverride(mode)
    fun updateSubColor(hexColor: String) = settingActions.updateSubColor(hexColor)
    fun updateSubPosition(position: Int) = settingActions.updateSubPosition(position)
    fun updateSubBackgroundBox(enabled: Boolean) = settingActions.updateSubBackgroundBox(enabled)
    fun updateSecondarySubPosition(position: Int) = settingActions.updateSecondarySubPosition(position)
    fun updateSecondarySubScale(scale: Float) = settingActions.updateSecondarySubScale(scale)
    fun clearSecondarySubtitle() = settingActions.clearSecondarySubtitle()
    fun updateHdrOverlayBrightness(value: Float) = settingActions.updateHdrOverlayBrightness(value)
    fun setSleepTimer(mode: SleepTimerMode) = queueAndTimer.setSleepTimer(mode)
    fun cancelAutoNextCountdown() = queueAndTimer.cancelAutoNextCountdown()
    fun triggerAutoNextNow() = queueAndTimer.triggerAutoNextNow()
    fun importExternalSubtitle(uri: Uri) = settingActions.importExternalSubtitle(uri)
    fun importExtensionExternalFile(uri: Uri, onUriSelected: (String) -> Unit) =
        settingActions.importExtensionExternalFile(uri, onUriSelected)
    fun openSiblingSubtitlePicker(onOpened: () -> Unit = {}) = settingActions.openSiblingSubtitlePicker(onOpened)
    fun openSecondarySiblingSubtitlePicker(onOpened: () -> Unit = {}, onFallbackLocalPicker: (() -> Unit)? = null) =
        settingActions.openSecondarySiblingSubtitlePicker(onOpened, onFallbackLocalPicker)
    fun selectSiblingSubtitle(picked: SiblingSubtitleLoader.Candidate) = settingActions.selectSiblingSubtitle(picked)
    fun importSecondaryExternalSubtitle(uri: Uri) = settingActions.importSecondaryExternalSubtitle(uri)

    fun seekToChapter(chapter: ChapterInfo) {
        performSeekTo(chapter.timeMs)
        showToast(appContext.localizedStringOrFallback(R.string.player_toast_chapter_seek, "Chapter: ${chapter.title}", chapter.title))
    }

    fun selectSubtitleTrack(id: Int) {
        _uiState.update { it.copy(userPickedSubtitle = true) }
        engine.setSubtitleTrack(id)
        bingeAndLoop.persistFolderSubtitleTrack(id, engine.tracks.value.subtitle)
    }

    fun selectAudioTrack(id: Int) {
        _uiState.update { it.copy(userPickedAudio = true) }
        engine.setAudioTrack(id)
        bingeAndLoop.persistFolderAudioTrack(id, engine.tracks.value.audio)
    }

    fun selectVideoTrack(id: Int) = engine.setVideoTrack(id)
    fun selectSpeed(rate: Float) = engine.setRate(rate)
    fun triggerSkipSegment(segment: SkipSegment) = bingeAndLoop.triggerSkipSegment(segment)
    fun dismissSkipSegmentPill() = bingeAndLoop.dismissSkipSegmentPill()
    fun markCurrentAsFolderIntroEnd() = bingeAndLoop.markCurrentAsFolderIntroEnd()
    fun markCurrentAsFolderOutroStart() = bingeAndLoop.markCurrentAsFolderOutroStart()
    fun clearFolderSkipPrefs() = bingeAndLoop.clearFolderSkipPrefs()
    fun setAutoSkipIntro(enabled: Boolean) = bingeAndLoop.setAutoSkipIntro(enabled)
    fun setAutoSkipOutro(enabled: Boolean) = bingeAndLoop.setAutoSkipOutro(enabled)
    fun setAbLoopPointA() = bingeAndLoop.setAbLoopPointA()
    fun setAbLoopPointB() = bingeAndLoop.setAbLoopPointB()
    fun clearAbLoop() = bingeAndLoop.clearAbLoop()
    fun setUserScrubbing(scrubbing: Boolean) = bingeAndLoop.setUserScrubbing(scrubbing)

    fun setShowEpisodeSheet(visible: Boolean) {
        if (visible) queueAndTimer.cancelAutoNextCountdown()
        _uiState.update { it.copy(showEpisodeSheet = visible) }
    }

    fun setShowSiblingSubDialog(visible: Boolean) {
        if (visible) queueAndTimer.cancelAutoNextCountdown()
        _uiState.update { it.copy(showSiblingSubDialog = visible) }
    }

    fun setActiveSideDrawerExtId(extId: String?) {
        if (extId != null) queueAndTimer.cancelAutoNextCountdown()
        _uiState.update { it.copy(activeSideDrawerExtId = extId) }
    }

    fun setSelectedPortraitCompanionExtId(extId: String?) = _uiState.update { it.copy(selectedPortraitCompanionExtId = extId) }

    internal fun showSeekToast(targetMs: Long) {
        val formatted = formatTimeMs(targetMs)
        showToast(appContext.localizedStringOrFallback(R.string.player_seek_to_label, "Seek to $formatted", formatted))
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
        toastClearJob?.cancel()
        toastClearJob = viewModelScope.launch {
            delay(2_200)
            _uiState.update { if (it.toastMessage == message) it.copy(toastMessage = null) else it }
        }
    }

    private fun handleMedia3RuntimeFallback(signal: RuntimeIncompatibleTrack, loadStillAwaitingTerminal: Boolean) {
        if (latestSettings.playback.enginePreference != EnginePreference.AUTO ||
            activeEngineOverride is SessionEngineOverride.ForceMedia3
        ) return
        if (loadStillAwaitingTerminal) {
            episodeLoaderRef?.notifyRuntimeFallbackNeeded(signal)
            return
        }
        val rawReq = _uiState.value.currentRequest ?: return
        val req = rawReq.copy(queue = _uiState.value.queue ?: rawReq.queue)
        PlaybackDiagLog.fallback(
            from = PlaybackEngineKind.MEDIA3,
            to = PlaybackEngineKind.MPV,
            stage = signal.diagStage,
            profile = signal.profile,
        )
        showToast(appContext.localizedStringOrFallback(R.string.player_toast_auto_fallback_mpv, "Switched automatically to Compatibility Engine"))
        submitLaunchRequest(
            request = req, settings = latestSettings, forceReload = true,
            engineOverride = SessionEngineOverride.ForceMpv(signal.profile),
            explicitResumeMs = resolveRuntimeFallbackResumeMs(engine.position.value), preserveExtensions = true,
        )
    }

    private fun handleEofStateIfNeeded(state: PlayerState) {
        val currentLoadId = activeLoadRequestId
        val decision = resolveEofHandlingDecision(state.eof, currentLoadId, eofHandledForLoadId, _uiState.value.resumeReady)
        eofHandledForLoadId = decision.nextEofHandledForLoadId
        if (!decision.shouldTriggerEof) return
        if (effectivePersistHistoryFor()) {
            progressCoordinator.activeEpisode?.let { ep ->
                PlayerExtensionHost.notifyPlaybackCompleted(ep.recordKey, state.durationMs.coerceAtLeast(0L))
            }
        }
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
        queueAndTimer.handlePostPauseEofTransition(currentLoadId)
    }

    private fun applyDefaultTrackSelectionIfNeeded(trackList: TrackList) {
        val (folderAppliedAudio, folderAppliedSub) = bingeAndLoop.tryApplyFolderTracks(trackList)
        val state = _uiState.value
        subtitleTrackCoordinator.applyDefaultTrackSelectionIfNeeded(
            trackList = trackList, settings = latestSettings, preparedPresent = state.prepared != null,
            episodeGeneration = state.episodeGeneration,
            userPickedAudio = state.userPickedAudio || folderAppliedAudio,
            userPickedSubtitle = state.userPickedSubtitle || folderAppliedSub,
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
        settingActions.launchAutoSubtitlesForEpisode(requestId, prepared)
        queueAndTimer.launchSiblingQueueRebuildIfNeeded(requestId, prepared, episodeSiblingNamesFlow)
    }

    private fun cancelActiveEpisodeJobs() {
        queueAndTimer.cancelEpisodeJobs()
        bingeAndLoop.cancelJobs()
        loadJob?.cancel()
        periodicSaveJob?.cancel()
        settingActions.cancelSubtitleJobs()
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
        queueAndTimer.cancelSleepTimer()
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
                PlayerExtensionHost.notifySessionEnded(ep.recordKey, finalPos.coerceAtLeast(0L), finalState.durationMs.coerceAtLeast(0L))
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
