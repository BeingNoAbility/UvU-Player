package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.player.AudioFocusController
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.HdrMode
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * 薄协调器 ViewModel：暴露统一 UI 状态，并将加载、进度、轨道/字幕分别委托给
 * [EpisodeLoader]、[PlaybackProgressCoordinator]、[SubtitleAndTrackCoordinator]；
 * 起播/暂停/后台返回/音频焦点仲裁统一由声明式 [PlaybackIntent] + [reconcile] 驱动。
 */
class PlayerSessionViewModel(
    appContext: Context,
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
    private val remoteFdDelegate = DelegatingMpvRemoteFdAccess { providerId ->
        MediaSourceRegistry.find(providerId)?.createRemoteFdAccessSession(appContext)
    }

    @Volatile private var appLogger: AppLogger? = initialLogger

    val engine: MpvPlayerEngine = MpvPlayerEngine(
        context = appContext,
        platformInfo = platformInfo,
        logger = initialLogger,
        remoteFdAccess = remoteFdDelegate,
        remoteFdSchemes = MediaSourceRegistry.registeredRemoteFdSchemes(),
    )

    private val episodeLoader = EpisodeLoader(
        appContext = appContext,
        engine = engine,
        remoteFdDelegate = remoteFdDelegate,
        progressCoordinator = progressCoordinator,
        isLowRamDevice = { platformInfo.isLowRamDevice },
    )

    val engineState: StateFlow<PlayerState> = engine.state
    val positionMs: StateFlow<Long> = engine.position
    val mediaInfo: StateFlow<MediaInfo?> = engine.mediaInfo
    val tracks: StateFlow<TrackList> = engine.tracks
    val chapters: StateFlow<List<ChapterInfo>> = engine.chapters

    private val _playbackIntent = MutableStateFlow(PlaybackIntent(foreground = true))
    internal val playbackIntent: StateFlow<PlaybackIntent> = _playbackIntent.asStateFlow()

    private val _uiState = MutableStateFlow(PlayerSessionUiState())
    val uiState: StateFlow<PlayerSessionUiState> = _uiState.asStateFlow()

    private val _seekEvents = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    val seekEvents: SharedFlow<Long> = _seekEvents.asSharedFlow()

    private val _pickLocalFileRequests = MutableSharedFlow<PickLocalFileRequest>(extraBufferCapacity = 4)
    val pickLocalFileRequests: SharedFlow<PickLocalFileRequest> = _pickLocalFileRequests.asSharedFlow()

    private val playbackSnapshotFlow = MutableStateFlow(PlaybackStatusSnapshot())
    private val zoomThrottle = VideoZoomThrottleState()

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

    private var latestSettings = PlayerSessionSettings()
    private var lastObservedGlobalSettings: PlayerSessionSettings? = null
    private val loadRequestSeq = AtomicLong(0L)
    @Volatile private var activeLoadRequestId: Long = 0L
    @Volatile private var eofHandledForLoadId: Long = -1L

    private var loadJob: Job? = null
    private var periodicSaveJob: Job? = null
    private var siblingSubJob: Job? = null
    private var manualSubJob: Job? = null
    private var extensionAttachJob: Job? = null
    private var toastClearJob: Job? = null

    /** 由 PlayerActivity 注册，用于在原地切集时同步更新 PlaybackQueueRegistry 与 intent（零 recreate）。 */
    var onQueueSelectionCommitted: ((index: Int, updatedQueue: PlaybackQueue) -> Unit)? = null

    /** 由 PlayerScreen 注册（主线程执行），在切集前、ON_STOP 与退出前触发非阻塞缩略图抓取。 */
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
        applyDefaultTrackSelectionIfNeeded(engine.tracks.value)
    }

    fun submitLaunchRequest(
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings = latestSettings,
        forceReload: Boolean = false,
    ) {
        require(request.initialPositionMs >= 0L) { "初始播放位置不能为负数" }
        if (settings !== latestSettings) mergeGlobalSettings(settings)
        if (!forceReload && _uiState.value.currentRequest == request) return

        val requestId = loadRequestSeq.incrementAndGet()
        activeLoadRequestId = requestId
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

            releaseActiveControllers()
            progressCoordinator.activateEpisode(null)
            val hadNonZeroZoom = zoomThrottle.currentZoom != 0f
            zoomThrottle.reset()
            _uiState.update { PlayerSessionUiState.forNewEpisode(request, requestId, latestSettings, it.toastMessage) }

            val startedEpisode = episodeLoader.executeEpisodePipeline(
                scope = viewModelScope,
                request = request,
                settings = latestSettings,
                hadNonZeroZoom = hadNonZeroZoom,
                isRequestActive = { activeLoadRequestId == requestId },
                playbackSnapshotFlow = playbackSnapshotFlow.asStateFlow(),
                seekEvents = _seekEvents.asSharedFlow(),
                isTvDevice = isTvDevice,
                logger = appLogger,
                onPrepared = { prep -> _uiState.update { it.copy(prepared = prep, credentialError = null, isPreparing = false) } },
                onError = { msg -> _uiState.update { it.copy(isPreparing = false, credentialError = msg) } },
                onAttachJobStarted = { extensionAttachJob = it },
                onControllersAttached = { created -> _uiState.update { it.copy(controllers = created) } },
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
            )
            if (startedEpisode != null && activeLoadRequestId == requestId) {
                startPostResumeTasks(requestId, startedEpisode.first, startedEpisode.second)
            }
        }
    }

    fun selectQueueIndex(index: Int) {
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

    fun retryCurrentPlayback() {
        _uiState.value.currentRequest?.let { submitLaunchRequest(it, latestSettings, forceReload = true) }
    }

    fun requestPlay() {
        _playbackIntent.update { it.onUserPlay() }
        if (_playbackIntent.value.shouldPlay) {
            engine.play()
        }
    }

    fun requestPause() {
        audioFocusController.abandonForPlayback()
        _playbackIntent.update { it.onUserPause() }
        engine.pause()
    }

    fun performSeekTo(targetMs: Long) {
        val duration = engine.state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        engine.seekTo(clamped)
        _seekEvents.tryEmit(clamped)
    }

    fun onLifecycleStop() {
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
        // 仅更新前台意图：若后台销毁了 Surface，reconcile 将等待 surfaceAttached == true（新 wid 绑定）后才 play。
        _playbackIntent.update { it.onForegroundChanged(true) }
    }

    /**
     * 在 PlayerActivity.finish() / isFinishing 时同步调用（早于底层 MainActivity.onResume）：
     * 立即暂停并向 PlaybackProgressWriter 同步入队最终进度且关闭后续写入，
     * 确保退出后 <300ms 秒重开 Read-Your-Own-Writes 与退后秒删历史绝不复活。
     */
    fun prepareForExit() {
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
            engine.setPropertyString("video-zoom", it)
            _uiState.update { state -> state.copy(activeVideoZoom = zoomFactor) }
        }
    }

    fun finishPinchZoom() {
        zoomThrottle.flushPending()?.let { engine.setPropertyString("video-zoom", it) }
        _uiState.update { state -> state.copy(activeVideoZoom = Math.pow(2.0, zoomThrottle.currentZoom.toDouble()).toFloat()) }
    }

    fun resetPinchZoom() {
        zoomThrottle.reset()
        engine.setPropertyString("video-zoom", "0.000")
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
        engine.setSubDelay(next)
    }

    fun resetSubDelay() {
        _uiState.update { it.copy(subDelaySec = 0.0) }
        engine.setSubDelay(0.0)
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

    fun selectHwdec(mode: String) =
        applyRuntimeSetting({ it.copy(hwdec = mode) }, { it.copy(currentHwdec = mode) }) { engine.setHardwareDecoding(mode) }

    fun selectHdrMode(mode: HdrMode) =
        applyRuntimeSetting({ it.copy(hdrMode = mode) }, { it.copy(currentHdrMode = mode) }) { engine.setHdrMode(mode) }

    fun selectAudioOutput(ao: String) =
        applyRuntimeSetting({ it.copy(audioOutput = ao) }, { it.copy(currentAudioOutput = ao) }) { engine.setAudioOutput(ao) }

    fun updateSubScale(value: Float) =
        applyRuntimeSetting({ it.copy(subtitleScale = value) }, { it.copy(subScale = value) }) { engine.setPropertyString("sub-scale", value.toString()) }

    fun updateSubBorder(value: Float) =
        applyRuntimeSetting({ it.copy(subtitleBorderSize = value) }, { it.copy(subBorder = value) }) { engine.setPropertyString("sub-border-size", value.toString()) }

    fun updateSubBold(value: Boolean) =
        applyRuntimeSetting({ it.copy(subtitleBold = value) }, { it.copy(subBold = value) }) { engine.setPropertyString("sub-bold", if (value) "yes" else "no") }

    fun updateSubStyleOverride(mode: String) =
        applyRuntimeSetting({ it.copy(subtitleStyleOverride = mode) }, { it.copy(subStyleOverride = mode) }) {
            engine.setPropertyString("sub-ass-override", mode)
        }

    fun setShowEpisodeSheet(visible: Boolean) = _uiState.update { it.copy(showEpisodeSheet = visible) }
    fun setShowSiblingSubDialog(visible: Boolean) = _uiState.update { it.copy(showSiblingSubDialog = visible) }
    fun setActiveSideDrawerExtId(extId: String?) = _uiState.update { it.copy(activeSideDrawerExtId = extId) }
    fun setSelectedPortraitCompanionExtId(extId: String?) = _uiState.update { it.copy(selectedPortraitCompanionExtId = extId) }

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
                    engine.addExternalSubtitle(subFile.absolutePath)
                    _uiState.update { it.copy(userPickedSubtitle = true) }
                    showToast("已加载外挂字幕")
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
            if (picked.displayName.endsWith(".sup", ignoreCase = true)) {
                showToast("正在加载蓝光字幕：${picked.displayName}")
            }
            val file = subtitleTrackCoordinator.downloadSiblingSubtitle(picked) ?: run {
                if (activeLoadRequestId == requestId) showToast("字幕下载失败：${picked.displayName}")
                return@launch
            }
            if (activeLoadRequestId != requestId) return@launch
            engine.addExternalSubtitle(file.absolutePath, title = picked.displayName.substringBeforeLast('.'))
            _uiState.update { it.copy(userPickedSubtitle = true) }
            showToast("已加载字幕：${picked.displayName}")
        }
    }

    private fun handleEofStateIfNeeded(state: PlayerState) {
        if (!state.eof) return
        val currentLoadId = activeLoadRequestId
        if (currentLoadId <= 0L || eofHandledForLoadId == currentLoadId || !_uiState.value.resumeReady) return
        eofHandledForLoadId = currentLoadId
        val queue = _uiState.value.queue
        val nextIndex = queue?.let { it.currentIndex + 1 }?.takeIf { it in queue.items.indices }
        if (latestSettings.playbackEndBehavior == PlaybackEndBehavior.AUTO_NEXT && nextIndex != null) {
            selectQueueIndex(nextIndex)
        } else {
            _playbackIntent.update { it.onUserPause() }
            engine.pause()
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

    private fun startPostResumeTasks(requestId: Long, episode: ActiveEpisodeSnapshot, prepared: PreparedEpisodeInfo) {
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
    }

    private fun cancelActiveEpisodeJobs() {
        loadJob?.cancel(); periodicSaveJob?.cancel(); siblingSubJob?.cancel(); manualSubJob?.cancel(); extensionAttachJob?.cancel()
    }

    private fun releaseActiveControllers() {
        val current = _uiState.value.controllers
        if (current.isNotEmpty()) {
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
        releaseActiveControllers()
        audioFocusController.abandonForPlayback()

        val loggerSnapshot = appLogger
        val finalState = engine.state.value

        engine.releaseAsync()
        progressCoordinator.submitFinalOnCleared(
            progressCoordinator.activeEpisode, engine.position.value, finalState.durationMs, finalState.eof, loggerSnapshot,
        )
        subtitleTrackCoordinator.closeTempFileSession()
    }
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
