package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.platform.isOnAndroidMainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 增强型 AndroidX Media3 主播放内核（承担 ~95%+ 播放）：
 * - `MediaCodec -> SurfaceView -> HWC` 零拷贝硬解直出 HDR10 / HLG / DV 8.1 / DV 7（实时 `libdovi` P7→8.1 或安全回退 HDR10）/ 硬件支持的 DV 5；
 * - 集成 `UvuFfmpegAudioRenderer`（AC3/EAC3/TrueHD/DTS/FLAC/Opus/Vorbis/ALAC）+ HDMI IEC61937 直通 + `DelayAudioProcessor`；
 * - 集成独立于视频管线的 `UvuSubtitleRenderer` + `SubtitleEngine`（`libass` / 二分流式 `.sup` PGS / VobSub / SRT→ASS）与并行 MKV 内嵌字体加载；
 * - 遵循 `handleAudioFocus = false`、`ExoPlayer.setVideoChangeFrameRateStrategy` 统一刷新率管理，以及首帧前 `onTracksChanged` 防漏网兼容核移交。
 */
@OptIn(UnstableApi::class)
internal class Media3PlayerEngine(
    private val context: Context,
    private val platformInfo: PlatformInfo = AndroidPlatformInfo(context),
    private val appLogger: AppLogger? = null,
    private val passthroughModeProvider: () -> AudioPassthroughMode = { AudioPassthroughMode.AUTO },
    private val tvRefreshRateModeProvider: () -> TvRefreshRateMode = { TvRefreshRateMode.SEAMLESS_ONLY },
    private val hdrOverlayBrightnessProvider: () -> Float = { 0.72f },
    private val enginePreferenceProvider: () -> EnginePreference = { EnginePreference.AUTO },
    private val suppressAutoFallbackProvider: () -> Boolean = { false },
    private val onCompatibilityFallbackRequired: ((signal: RuntimeIncompatibleTrack, loadStillAwaitingTerminal: Boolean) -> Unit)? = null,
) : PlaybackEngine {

    override val engineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3
    override val kernelName: String = "Media3 (ExoPlayer 1.11.2)"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class PendingExternalSubRequest(
        val source: ExternalSubtitleSource,
        val selectImmediately: Boolean,
        val silent: Boolean,
        val loadGen: Long,
        val mediaGen: Long,
        val switchSeq: Long?,
    )

    // 单消费者无界 FIFO 通道：保证多条外部字幕注册顺序完全确定，且与切集 mediaGeneration 原子校验防幽灵轨
    private val externalSubChannel = Channel<PendingExternalSubRequest>(Channel.UNLIMITED)

    val subtitleEngine: SubtitleEngine = SubtitleEngine(
        context = context.applicationContext,
        isConstrainedMemory = platformInfo.isConstrainedMemoryDevice,
        appLogger = appLogger,
    )

    private val stereoDownmixAudioProcessor = StereoDownmixAudioProcessor()
    private val delayAudioProcessor = DelayAudioProcessor()
    private val volumeBoostAudioProcessor = VolumeBoostAudioProcessor()
    private val isConstrained = platformInfo.isConstrainedMemoryDevice
    private val telemetry = Media3PlaybackTelemetry()
    private val trackRegistry = Media3TrackSelectionRegistry()
    private val redirectRecovery = WebDavRedirectRecoveryTracker()
    private val passthroughFallback = PassthroughFallbackTracker()

    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()
    private val _position = MutableStateFlow(0L)
    override val position: StateFlow<Long> = _position.asStateFlow()
    private val _mediaInfo = MutableStateFlow<MediaInfo?>(null)
    override val mediaInfo: StateFlow<MediaInfo?> = _mediaInfo.asStateFlow()
    private val _tracks = MutableStateFlow(TrackList())
    override val tracks: StateFlow<TrackList> = _tracks.asStateFlow()
    private val _chapters = MutableStateFlow<List<ChapterInfo>>(emptyList())
    override val chapters: StateFlow<List<ChapterInfo>> = _chapters.asStateFlow()
    private val _surfaceAttached = MutableStateFlow(false)
    override val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    override val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()
    private val _frameClockAnchor = MutableStateFlow<FrameClockAnchor?>(null)
    override val frameClockAnchor: StateFlow<FrameClockAnchor?> = _frameClockAnchor.asStateFlow()

    @Volatile private var player: ExoPlayer? = null
    @Volatile private var trackSelector: DefaultTrackSelector? = null
    @Volatile private var attachedSurface: Surface? = null
    @Volatile private var currentSource: PlaybackMediaSource? = null
    private val byteSessionLock = Any()
    @Volatile private var activeByteSession: PlaybackByteSession? = null
    private var activeByteSessionGen: Long = -1L
    @Volatile private var builtPassthroughMode: AudioPassthroughMode? = null
    private val subSwitchSeq = AtomicLong(0L)
    @Volatile private var audioDelayMs: Long = 0L
    @Volatile private var playbackRate: Float = 1.0f
    @Volatile private var volumePercent: Int = 100
    @Volatile private var isMuted: Boolean = false
    @Volatile private var hasRenderedFirstFrame: Boolean = false
    @Volatile private var released: Boolean = false
    private val releaseRequested = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()

    private val loadGeneration = AtomicLong(0L)
    private val fallbackNotifiedForLoad = AtomicBoolean(false)
    private val observedCrossOriginRedirect = AtomicBoolean(false)
    @Volatile private var activeDv7TransformMode: Dv7TransformMode = Dv7TransformMode.NONE
    @Volatile private var activeExternalAudioLabels: List<String> = emptyList()
    @Volatile private var externalAudioAutoSelectedGen: Long = -1L
    @Volatile private var lastExplicitAudioTrackId: Int? = null
    @Volatile private var loadTerminalDeferred: CompletableDeferred<PlaybackStatus>? = null
    private var heartbeatJob: Job? = null
    private var fontExtractionJob: Job? = null

    private val mediaSourceFactory = Media3MediaSourceFactory(
        context = context,
        isConstrained = isConstrained,
        appLogger = appLogger,
        getOrCreateByteSession = ::getOrCreateByteSession,
        onCrossOriginRedirect = { observedCrossOriginRedirect.set(true) },
        isRedirectedOrStarted = { observedCrossOriginRedirect.get() || hasRenderedFirstFrame },
    )

    private val frameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, _, _ ->
        _frameClockAnchor.value = FrameClockAnchor(
            presentationTimeUs = presentationTimeUs,
            releaseTimeNs = releaseTimeNs,
            speed = _state.value.rate,
            recordedMonoNs = SystemClock.elapsedRealtimeNanos(),
        )
    }

    private val videoEventListener = Media3TelemetryVideoListener(telemetry, { updateHdrOverlayDimmer() }, ::publishMediaInfoSnapshot)
    private val audioEventListener = Media3TelemetryAudioListener(telemetry, ::publishMediaInfoSnapshot)

    private val playerListener = Media3PlayerEventListener(
        object : Media3PlayerListenerHost {
            override fun currentExoPlayer(): ExoPlayer? = player
            override fun currentPlayerState(): PlayerState = _state.value
            override fun isFirstFrameRendered(): Boolean = hasRenderedFirstFrame
            override fun markFirstFrameRendered() {
                hasRenderedFirstFrame = true
                telemetry.emitDecoderDiagIfChanged(hasRenderedFirstFrame = true)
            }
            override fun updatePlayerState(transform: (PlayerState) -> PlayerState) { _state.update(transform) }
            override fun completeLoadTerminal(status: PlaybackStatus) = this@Media3PlayerEngine.completeLoadTerminal(status)
            override fun publishMediaInfoSnapshot() = this@Media3PlayerEngine.publishMediaInfoSnapshot()
            override fun updateHdrOverlayDimmer() = this@Media3PlayerEngine.updateHdrOverlayDimmer()
            override fun onVideoSizeUpdated(width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float) {
                telemetry.videoW = width
                telemetry.videoH = height
                telemetry.rotation = unappliedRotationDegrees
                if (pixelWidthHeightRatio > 0f) telemetry.sar = pixelWidthHeightRatio
                publishMediaInfoSnapshot()
            }
            override fun onFallbackTextCues(lines: List<String>) = subtitleEngine.onFallbackTextCues(lines)
            override fun onTracksUpdated(tracks: Tracks) = handleTracksUpdated(tracks)
            override fun onPlaybackError(error: PlaybackException) = handlePlayerError(error)
        },
    )

    init {
        scope.launch(Dispatchers.IO) {
            for (req in externalSubChannel) {
                processExternalSubtitleRequest(req)
            }
        }
    }

    override fun needsInit(): Boolean = player == null || released

    override fun init(config: PlayerConfig) {
        released = false
        stereoDownmixAudioProcessor.setMode(config.stereoDownmixMode)
        runOnMain {
            if (player != null) return@runOnMain
            buildExoPlayerLocked()
            subtitleEngine.applyStyle(
                Media3TrackAndStatsMapper.buildSubtitleStyleConfig(config, hdrOverlayBrightnessProvider()),
            )
            startPositionHeartbeatLocked()
        }
    }

    override fun applyRuntimeConfig(config: PlayerConfig) {
        setStereoDownmixMode(config.stereoDownmixMode)
        subtitleEngine.applyStyle(
            Media3TrackAndStatsMapper.buildSubtitleStyleConfig(config, hdrOverlayBrightnessProvider()),
        )
        runOnMain {
            player?.setVideoChangeFrameRateStrategy(
                Media3TrackAndStatsMapper.resolveFrameRateStrategy(tvRefreshRateModeProvider()),
            )
        }
    }

    override fun attachSurface(surface: Surface) {
        attachedSurface = surface
        _surfaceAttached.value = true
        runOnMain { player?.setVideoSurface(surface) }
    }

    override fun updateSurfaceSize(width: Int, height: Int) = Unit

    override fun detachSurface() {
        attachedSurface = null
        _surfaceAttached.value = false
        runOnMain { player?.clearVideoSurface() }
    }

    override fun detachSurface(surface: Surface) {
        if (attachedSurface !== surface) return
        detachSurface()
    }

    override suspend fun beginSourceSwitch() {
        loadGeneration.incrementAndGet()
        subSwitchSeq.incrementAndGet()
        fontExtractionJob?.cancel()
        fontExtractionJob = null
        completeLoadTerminal(PlaybackStatus.IDLE)
        val oldSmb = detachActiveByteSessionLocked()
        runCatching { oldSmb?.abortSession() }
        withContext(Dispatchers.Main.immediate) {
            player?.stop()
            player?.clearMediaItems()
        }
        withContext(Dispatchers.IO) { runCatching { oldSmb?.close() } }
        subtitleEngine.resetForNewMedia()
    }

    override fun releaseAsync(): Deferred<Unit> {
        if (!releaseRequested.compareAndSet(false, true)) return releaseDone
        released = true
        loadGeneration.incrementAndGet()
        subSwitchSeq.incrementAndGet()
        externalSubChannel.close()
        fontExtractionJob?.cancel()
        fontExtractionJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        completeLoadTerminal(PlaybackStatus.IDLE)
        val oldSmb = detachActiveByteSessionLocked()
        runCatching { oldSmb?.abortSession() }

        runOnMain {
            try {
                releaseExoPlayerOnlyOnMain()
                attachedSurface = null
                _surfaceAttached.value = false
                subtitleEngine.close()
            } finally {
                if (oldSmb != null) {
                    scope.launch(Dispatchers.IO) {
                        try { runCatching { oldSmb.close() } } finally { releaseDone.complete(Unit); scope.cancel() }
                    }
                } else {
                    releaseDone.complete(Unit)
                    scope.cancel()
                }
            }
        }
        return releaseDone
    }

    override fun close() {
        if (isOnAndroidMainThread()) releaseAsync() else runBlocking { releaseAsync().await() }
    }

    override fun load(source: PlaybackMediaSource) {
        val gen = loadGeneration.incrementAndGet()
        val oldSmb = resetStateForNewLoad(source)
        val deferred = CompletableDeferred<PlaybackStatus>()
        loadTerminalDeferred = deferred

        scope.launch {
            if (oldSmb != null) withContext(Dispatchers.IO) { runCatching { oldSmb.close() } }
            if (gen != loadGeneration.get() || released) return@launch

            val probeResult = resolveProbeAndStartFonts(source, gen)
            if (gen != loadGeneration.get() || released) return@launch
            if (probeResult != null) {
                if (probeResult.chapters.isNotEmpty()) _chapters.value = probeResult.chapters
                probeResult.dolbyVisionProfile?.let { telemetry.dvProfile = it }
            }
            prepareAndStartLoadedSource(source, gen, probeResult, deferred)
        }
    }

    private fun resetStateForNewLoad(source: PlaybackMediaSource): PlaybackByteSession? {
        subSwitchSeq.incrementAndGet()
        fallbackNotifiedForLoad.set(false)
        observedCrossOriginRedirect.set(false)
        redirectRecovery.reset()
        passthroughFallback.reset()
        lastExplicitAudioTrackId = null
        hasRenderedFirstFrame = false
        currentSource = source
        telemetry.reset()
        // 切集/重加载时与 MPV 对齐清零音频延迟，防止延迟串集且破坏下一集 HDMI 音频直通
        audioDelayMs = 0L
        delayAudioProcessor.setDelayMs(0L)
        _mediaInfo.value = null
        _frameClockAnchor.value = null
        _chapters.value = emptyList()
        _tracks.value = TrackList()
        _position.value = 0L

        fontExtractionJob?.cancel()
        fontExtractionJob = null
        val oldSmb = detachActiveByteSessionLocked()
        runCatching { oldSmb?.abortSession() }
        subtitleEngine.resetForNewMedia()

        _state.update {
            it.copy(status = PlaybackStatus.LOADING, durationMs = 0L, paused = true, buffering = true, eof = false, error = null)
        }
        return oldSmb
    }

    private suspend fun resolveProbeAndStartFonts(source: PlaybackMediaSource, gen: Long): ContainerProbeResult? {
        // 优先复用 EpisodeLoader 播前探测结果（零二次 SMB/HTTP 往返），仅缺失时补探测；按需启动 MKV 字体提取
        val probeResult = source.probeResult ?: withContext(Dispatchers.IO) {
            runCatching { mediaSourceFactory.probeSource(source, gen) }.getOrNull()
        }
        val attOff = probeResult?.attachmentsOffset
        val attSize = probeResult?.attachmentsSize
        if (attOff != null && attSize != null && attSize > 0L) {
            launchAsyncMkvFontExtraction(source, attOff, attSize, gen)
        }
        return probeResult
    }

    private fun prepareAndStartLoadedSource(
        source: PlaybackMediaSource,
        gen: Long,
        probeResult: ContainerProbeResult?,
        deferred: CompletableDeferred<PlaybackStatus>,
    ) {
        val dv7Mode = mediaSourceFactory.resolveDv7TransformModeForPlayback(platformInfo.hdrCapabilities, probeResult)
        try {
            // 若用户切换了 HDMI 音频直通模式（或上一集触发过直通降级），重建 ExoPlayer 使 DefaultAudioSink 立即生效
            if (player != null && builtPassthroughMode != effectivePassthroughMode()) {
                releaseExoPlayerOnlyOnMain()
            }
            val exo = player ?: buildExoPlayerLocked()
            activeDv7TransformMode = dv7Mode
            val configured = mediaSourceFactory.createConfiguredMediaSource(source, gen, dv7Mode)
            if (configured == null) {
                val errMsg = Media3TrackAndStatsMapper.loadSourceErrorMessage(context)
                _state.update { it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false, paused = true) }
                deferred.complete(PlaybackStatus.ERROR)
                return
            }
            activeExternalAudioLabels = configured.externalAudioLabels
            exo.setVideoChangeFrameRateStrategy(
                Media3TrackAndStatsMapper.resolveFrameRateStrategy(tvRefreshRateModeProvider()),
            )
            exo.playWhenReady = false
            exo.setMediaSource(configured.mediaSource)
            exo.prepare()
            attachedSurface?.let { s -> if (s.isValid) exo.setVideoSurface(s) }
        } catch (cancelled: CancellationException) {
            deferred.complete(PlaybackStatus.ERROR)
            throw cancelled
        } catch (err: Throwable) {
            val errMsg = Media3TrackAndStatsMapper.loadSourceErrorMessage(context, err.message)
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false, paused = true) }
            deferred.complete(PlaybackStatus.ERROR)
        }
    }

    private fun handleTracksUpdated(tracks: Tracks) {
        val rebuilt = trackRegistry.rebuildTracksSnapshot(tracks, activeExternalAudioLabels, subtitleEngine)
        _tracks.value = rebuilt.trackList
        // 首条调用方外挂音轨每代次自动选中一次，与 MPV `audio-add ... select` 行为保持一致
        val curGen = loadGeneration.get()
        val extAudioId = rebuilt.firstExternalAudioId
        if (extAudioId != null && externalAudioAutoSelectedGen != curGen) {
            externalAudioAutoSelectedGen = curGen
            if (!rebuilt.firstExternalAudioSelected) setAudioTrack(extAudioId)
        }
        if (tracks.groups.isNotEmpty()) {
            passthroughFallback.applyPendingRestore(curGen, trackSelector, trackRegistry, subtitleEngine)
        }
        // 防漏网安全网（覆盖 .ts / .m2ts 等未播前探测流）：仅 AUTO 模式、非单次强制 Media3、非 HLS/DASH 自适应流且首帧前检出不兼容流时移交兼容核
        val src = currentSource
        val isAdaptive = src != null && PlaybackEngineRouter.isAdaptiveStreamingMedia(src.url, src.displayName)
        if (enginePreferenceProvider() == EnginePreference.AUTO &&
            !suppressAutoFallbackProvider() &&
            !isAdaptive &&
            !hasRenderedFirstFrame &&
            !fallbackNotifiedForLoad.get()
        ) {
            val incompatible = Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(tracks, platformInfo.hdrCapabilities)
            if (incompatible != null && fallbackNotifiedForLoad.compareAndSet(false, true)) {
                val stillAwaiting = loadTerminalDeferred?.isCompleted == false
                appLogger?.appEvent(
                    "Media3",
                    "Pre-first-frame fallback -> MPV (${incompatible.profile}, stage=${incompatible.diagStage}, awaiting=$stillAwaiting): ${incompatible.reason}",
                    LogLevel.INFO,
                )
                onCompatibilityFallbackRequired?.invoke(incompatible, stillAwaiting)
                return
            }
        }
        updateHdrOverlayDimmer()
        publishMediaInfoSnapshot()
    }

    private fun handlePlayerError(error: PlaybackException) {
        if (tryRecoverExpiredRedirectSource(error) || tryRecoverPassthroughFailure(error)) return
        val msg = Media3TrackAndStatsMapper.buildUserErrorMessage(context, error)
        appLogger?.appEvent("Media3", "PlaybackException(${error.errorCodeName}): ${error.message}", LogLevel.ERROR)
        _state.update { it.copy(status = PlaybackStatus.ERROR, paused = true, buffering = false, error = msg) }
        completeLoadTerminal(PlaybackStatus.ERROR)
    }

    private fun effectivePassthroughMode(): AudioPassthroughMode =
        if (passthroughFallback.isDowngraded()) AudioPassthroughMode.OFF else passthroughModeProvider()

    private fun tryRecoverPassthroughFailure(error: PlaybackException): Boolean {
        if (released) return false
        val exo = player ?: return false
        val source = currentSource ?: return false
        val ffmpegCodec = passthroughFallback.tryAcquireFallback(error, effectivePassthroughMode(), audioDelayMs) ?: return false

        val curGen = loadGeneration.get()
        val awaitingTerminal = loadTerminalDeferred?.isCompleted == false
        val wasPlaying = exo.playWhenReady
        val resumePosMs = maxOf(exo.currentPosition, _position.value).coerceAtLeast(0L)
        val restorePlan = PassthroughFallbackTracker.buildTrackRestorePlan(
            curGen, awaitingTerminal, lastExplicitAudioTrackId, subtitleEngine.activeExternalTrackId, _tracks.value,
        )
        telemetry.clearAudioForPassthroughDowngrade()
        releaseExoPlayerOnlyOnMain()

        val recovered = runCatching {
            val rebuiltExo = buildExoPlayerLocked()
            if (restorePlan.subtitleMode == PassthroughSubtitleRestoreMode.DISABLE_TEXT) {
                trackSelector?.let { trackRegistry.disableTextTracks(it) }
            }
            val configured = mediaSourceFactory.createConfiguredMediaSource(source, curGen, activeDv7TransformMode)
                ?: return@runCatching false
            activeExternalAudioLabels = configured.externalAudioLabels
            passthroughFallback.armTrackRestore(restorePlan)
            attachedSurface?.let { s -> if (s.isValid) rebuiltExo.setVideoSurface(s) }
            _state.update { it.copy(buffering = true, error = null) }
            if (awaitingTerminal) {
                rebuiltExo.setMediaSource(configured.mediaSource)
                rebuiltExo.playWhenReady = false
            } else {
                rebuiltExo.setMediaSource(configured.mediaSource, resumePosMs)
                rebuiltExo.playWhenReady = wasPlaying
            }
            rebuiltExo.prepare()
            true
        }.getOrDefault(false)
        if (!recovered) return false

        appLogger?.appEvent("Media3", "HDMI passthrough init failed ($ffmpegCodec); downgraded to FFmpeg PCM (awaiting=$awaitingTerminal)", LogLevel.WARN)
        PlaybackDiagLog.fallback(PlaybackEngineKind.MEDIA3, PlaybackEngineKind.MEDIA3, "passthrough_pcm", null)
        _userMessages.tryEmit(Media3TrackAndStatsMapper.passthroughFallbackPcmMessage(context))
        return true
    }

    /** WebDAV 302 签名直链过期有界原地续链（60 秒窗口内最多重试 2 次）。 */
    private fun tryRecoverExpiredRedirectSource(error: PlaybackException): Boolean {
        val exo = player ?: return false
        val source = currentSource ?: return false
        val (httpCode, attempt, maxAttempts) = redirectRecovery.tryAcquireAttempt(
            sourceKind = source.sourceKind,
            error = error,
            observedRedirectOrStarted = observedCrossOriginRedirect.get() || hasRenderedFirstFrame,
        ) ?: return false

        val resumePosMs = maxOf(exo.currentPosition, _position.value).coerceAtLeast(0L)
        val wasPlaying = exo.playWhenReady
        val configured = mediaSourceFactory.createConfiguredMediaSource(source, loadGeneration.get(), activeDv7TransformMode)
            ?: return false
        activeExternalAudioLabels = configured.externalAudioLabels

        appLogger?.appEvent(
            "Media3",
            "WebDAV 302 CDN link expired (HTTP $httpCode), refreshing from canonical URL at ${resumePosMs}ms (attempt=$attempt/$maxAttempts)",
            LogLevel.INFO,
        )
        _state.update { it.copy(buffering = true, error = null) }
        exo.setMediaSource(configured.mediaSource, resumePosMs)
        exo.playWhenReady = wasPlaying
        exo.prepare()
        return true
    }

    override suspend fun awaitCurrentLoadTerminal(): PlaybackStatus =
        loadTerminalDeferred?.await() ?: _state.value.status

    override suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val p = player ?: return@withContext false
            if (positionMs != null && positionMs > 0L) {
                p.setSeekParameters(SeekParameters.EXACT)
                p.seekTo(positionMs)
                _position.value = positionMs
            }
            p.playWhenReady = autoUnpause
            true
        }

    override fun play() {
        runOnMain {
            val p = player ?: return@runOnMain
            if (p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0L)
                _state.update { it.copy(eof = false) }
            }
            p.playWhenReady = true
        }
    }

    override fun pause() { runOnMain { player?.playWhenReady = false } }

    override fun seekTo(positionMs: Long, exact: Boolean) {
        val clamped = positionMs.coerceAtLeast(0L)
        runOnMain {
            val p = player ?: return@runOnMain
            _frameClockAnchor.value = null
            p.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            p.seekTo(clamped)
            _position.value = clamped
            if (_state.value.eof) _state.update { it.copy(eof = false) }
            subtitleEngine.onSeek(clamped)
        }
    }

    override fun setVolume(volume: Int) { volumePercent = volume.coerceIn(0, 200); applyEffectiveVolume() }
    override fun setMuted(muted: Boolean) { isMuted = muted; applyEffectiveVolume() }
    override fun setNightAudioDrc(enabled: Boolean) { volumeBoostAudioProcessor.setNightDrcEnabled(enabled) }
    override fun setStereoDownmixMode(mode: StereoDownmixMode) {
        val previous = stereoDownmixAudioProcessor.currentMode()
        stereoDownmixAudioProcessor.setMode(mode)
        val channelCountTransition = (previous == StereoDownmixMode.OFF) != (mode == StereoDownmixMode.OFF)
        if (!channelCountTransition) return
        runOnMain {
            val exo = player ?: return@runOnMain
            val source = currentSource ?: return@runOnMain
            if (exo.playbackState == Player.STATE_IDLE) return@runOnMain
            val resumePosMs = maxOf(exo.currentPosition, _position.value).coerceAtLeast(0L)
            val wasPlaying = exo.playWhenReady
            val configured = mediaSourceFactory.createConfiguredMediaSource(source, loadGeneration.get(), activeDv7TransformMode)
                ?: return@runOnMain
            activeExternalAudioLabels = configured.externalAudioLabels
            exo.setMediaSource(configured.mediaSource, resumePosMs)
            exo.playWhenReady = wasPlaying
            exo.prepare()
        }
    }
    override fun setRate(rate: Float) {
        val clamped = rate.coerceIn(0.25f, 8.0f)
        playbackRate = clamped
        runOnMain { player?.setPlaybackSpeed(clamped) }
    }

    override fun forceError(message: String) {
        runOnMain {
            player?.stop()
            _state.update { it.copy(status = PlaybackStatus.ERROR, paused = true, buffering = false, error = message) }
            completeLoadTerminal(PlaybackStatus.ERROR)
        }
    }

    override fun setAudioTrack(id: Int) {
        lastExplicitAudioTrackId = id
        runOnMain { trackSelector?.let { trackRegistry.selectAudioTrack(it, id) } }
    }
    override fun setVideoTrack(id: Int) { runOnMain { trackSelector?.let { trackRegistry.selectVideoTrack(it, id) } } }

    override fun setSubtitleTrack(id: Int) {
        runOnMain {
            val selector = trackSelector ?: return@runOnMain
            val loadGen = loadGeneration.get()
            val switchSeq = subSwitchSeq.incrementAndGet()
            if (id <= 0) {
                subtitleEngine.selectEmbeddedOrOff(enabled = false)
                trackRegistry.disableTextTracks(selector)
                refreshTracksExternalSelection()
                return@runOnMain
            }
            if (id >= SubtitleEngine.EXTERNAL_TRACK_ID_BASE) {
                scope.launch(Dispatchers.IO) {
                    val ok = subtitleEngine.selectExternalTrack(id)
                    if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@launch
                    if (ok) {
                        subtitleEngine.onSeek(_position.value)
                        withContext(Dispatchers.Main.immediate) {
                            if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@withContext
                            trackSelector?.let { trackRegistry.disableTextTracks(it) }
                            refreshTracksExternalSelection()
                        }
                    } else {
                        _userMessages.tryEmit(Media3TrackAndStatsMapper.extSubSwitchFailedMessage(context))
                    }
                }
                return@runOnMain
            }
            subtitleEngine.selectEmbeddedOrOff(enabled = true)
            trackRegistry.selectEmbeddedSubtitleTrack(selector, id)
            refreshTracksExternalSelection()
        }
    }

    override fun addExternalSubtitle(source: ExternalSubtitleSource, selectImmediately: Boolean, silent: Boolean) {
        if (released) return
        externalSubChannel.trySend(
            PendingExternalSubRequest(
                source = source,
                selectImmediately = selectImmediately,
                silent = silent,
                loadGen = loadGeneration.get(),
                mediaGen = subtitleEngine.currentMediaGeneration(),
                switchSeq = if (selectImmediately) subSwitchSeq.incrementAndGet() else null,
            ),
        )
    }

    private suspend fun processExternalSubtitleRequest(req: PendingExternalSubRequest) {
        val isStale = {
            req.loadGen != loadGeneration.get() || released ||
                (req.selectImmediately && req.switchSeq != subSwitchSeq.get())
        }
        if (isStale()) return
        val newId = subtitleEngine.addExternalSubtitle(req.source, req.selectImmediately, req.mediaGen)
        if (isStale()) return
        if (newId == null) {
            if (!req.silent) _userMessages.tryEmit(Media3TrackAndStatsMapper.subLoadFailedMessage(context, req.source.displayName))
            val action = if (req.selectImmediately) "open" else "register"
            appLogger?.appEvent("Media3", "External subtitle failed to $action (${req.source.displayName})", LogLevel.WARN)
            return
        }
        if (req.selectImmediately) subtitleEngine.onSeek(_position.value)
        withContext(Dispatchers.Main.immediate) {
            if (isStale()) return@withContext
            if (req.selectImmediately) trackSelector?.let { trackRegistry.disableTextTracks(it) }
            refreshTracksExternalSelection()
        }
        if (req.selectImmediately && !req.silent) {
            _userMessages.tryEmit(Media3TrackAndStatsMapper.subLoadedMessage(context, req.source.displayName))
        }
        val stateWord = if (req.selectImmediately) "loaded" else "registered silently"
        appLogger?.appEvent("Media3", "External subtitle $stateWord (id=$newId, name=${req.source.displayName})", LogLevel.INFO)
    }

    override fun setSecondarySubtitle(source: ExternalSubtitleSource?) {
        val loadGen = loadGeneration.get()
        if (source == null) {
            subtitleEngine.setSecondarySubtitle(null)
            return
        }
        scope.launch(Dispatchers.IO) {
            if (loadGen != loadGeneration.get() || released) return@launch
            val ok = subtitleEngine.setSecondarySubtitle(source)
            if (loadGen != loadGeneration.get() || released) return@launch
            val msg = if (ok) {
                Media3TrackAndStatsMapper.secSubLoadedMessage(context, source.displayName)
            } else {
                Media3TrackAndStatsMapper.secSubLoadFailedMessage(context, source.displayName)
            }
            _userMessages.tryEmit(msg)
        }
    }

    override fun applySubtitleStyle(style: SubtitleStyleConfig) {
        subtitleEngine.applyStyle(style)
        updateHdrOverlayDimmer(style.hdrBrightness)
    }

    override fun setSubtitleDelayMs(delayMs: Long) { subtitleEngine.setDelayMs(delayMs) }
    override fun setVideoAspectMode(mode: VideoAspectMode) = Unit
    override fun setVideoZoom(zoomFactor: Float) = Unit

    override fun setAudioDelayMs(delayMs: Long) {
        val prev = audioDelayMs
        audioDelayMs = delayMs
        delayAudioProcessor.setDelayMs(delayMs)
        if (delayMs != 0L && telemetry.audioPassthrough && prev == 0L) {
            _userMessages.tryEmit(Media3TrackAndStatsMapper.audioDelayPassthroughNote(context))
        }
    }

    override suspend fun readLiveStats(): LivePlaybackStats = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext LivePlaybackStats()
        LivePlaybackStats(
            fps = telemetry.videoFps.takeIf { it > 0.0 },
            droppedFrames = telemetry.droppedFramesTotal,
            avSyncMs = telemetry.computeHonestAvSyncMs(p, _frameClockAnchor.value),
            cacheSeconds = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)) / 1000.0,
            cacheUsedBytes = null,
        )
    }

    // ==================== Internal ExoPlayer & ByteSession Lifecycle ====================

    private fun releaseExoPlayerOnlyOnMain() {
        player?.let { p ->
            p.removeListener(playerListener)
            p.clearVideoFrameMetadataListener(frameMetadataListener)
            p.clearVideoSurface()
            p.stop()
            p.release()
        }
        player = null; trackSelector = null; builtPassthroughMode = null
    }

    private fun buildExoPlayerLocked(): ExoPlayer {
        val effectiveMode = effectivePassthroughMode()
        builtPassthroughMode = effectiveMode
        val renderersFactory = UvuMedia3RenderersFactory(
            context = context,
            audioPipeline = Media3AudioPipelineConfig(
                stereoDownmixAudioProcessor = stereoDownmixAudioProcessor,
                delayAudioProcessor = delayAudioProcessor,
                volumeBoostAudioProcessor = volumeBoostAudioProcessor,
                passthroughModeProvider = ::effectivePassthroughMode,
                audioDelayMsProvider = { audioDelayMs },
            ),
            videoEventListener = videoEventListener,
            audioEventListener = audioEventListener,
            subtitleEngine = subtitleEngine,
        )
        val built = mediaSourceFactory.buildExoPlayer(renderersFactory)
        trackSelector = built.trackSelector
        val exo = built.player
        exo.setVideoChangeFrameRateStrategy(
            Media3TrackAndStatsMapper.resolveFrameRateStrategy(tvRefreshRateModeProvider()),
        )
        exo.addListener(playerListener)
        exo.setVideoFrameMetadataListener(frameMetadataListener)
        player = exo
        applyEffectiveVolume()
        if (playbackRate != 1.0f) exo.setPlaybackSpeed(playbackRate)
        return exo
    }

    private fun getOrCreateByteSession(factory: PlaybackByteSessionFactory, gen: Long): PlaybackByteSession? =
        synchronized(byteSessionLock) {
            if (gen != loadGeneration.get() || released) return@synchronized null
            val existing = activeByteSession
            if (existing != null && activeByteSessionGen == gen && !existing.isClosedOrAborted) return@synchronized existing
            factory.openSession().also { activeByteSession = it; activeByteSessionGen = gen }
        }

    private fun detachActiveByteSessionLocked(): PlaybackByteSession? = synchronized(byteSessionLock) {
        activeByteSession.also { activeByteSession = null; activeByteSessionGen = -1L }
    }

    private fun launchAsyncMkvFontExtraction(source: PlaybackMediaSource, attachmentsOffset: Long, attachmentsSize: Long, gen: Long) {
        fontExtractionJob?.cancel()
        fontExtractionJob = scope.launch(Dispatchers.IO) {
            try {
                val count = mediaSourceFactory.extractEmbeddedFonts(
                    source, attachmentsOffset, attachmentsSize, gen,
                    isCancelled = { gen != loadGeneration.get() || released || !isActive },
                    onFontReady = { name, data -> if (gen == loadGeneration.get() && !released) subtitleEngine.addEmbeddedFont(name, data) },
                )
                if (count > 0 && gen == loadGeneration.get() && !released) {
                    subtitleEngine.reloadFonts()
                    appLogger?.appEvent("Media3", "Extracted $count embedded MKV font(s)", LogLevel.INFO)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                appLogger?.appEvent("Media3", "MKV font extraction skipped: ${t.message}", LogLevel.WARN)
            }
        }
    }

    private fun refreshTracksExternalSelection() {
        _tracks.value = trackRegistry.refreshExternalSubtitleSelection(_tracks.value, subtitleEngine)
    }

    private fun startPositionHeartbeatLocked() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            var lastHealthAtMs = SystemClock.elapsedRealtime()
            while (isActive && !released) {
                player?.let { p ->
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    if (pos != _position.value) _position.value = pos
                    lastHealthAtMs = Media3TrackAndStatsMapper.emitHealthHeartbeatIfDue(
                        p, pos, telemetry.droppedFramesTotal, lastHealthAtMs,
                    )
                }
                delay(40L)
            }
        }
    }

    private fun updateHdrOverlayDimmer(overrideBrightness: Float? = null) {
        val target = if (telemetry.buildHdrInfo()?.isHDR == true) {
            (overrideBrightness ?: hdrOverlayBrightnessProvider()).coerceIn(0.4f, 1.0f)
        } else {
            1.0f
        }
        subtitleEngine.setHdrDimmer(target)
    }

    private fun publishMediaInfoSnapshot() {
        val dur = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: _state.value.durationMs
        _mediaInfo.value = telemetry.toMediaInfo(currentSource, dur)
        telemetry.emitDecoderDiagIfChanged(hasRenderedFirstFrame)
    }

    private fun applyEffectiveVolume() {
        val boostGain = if (!isMuted && volumePercent > 100) (volumePercent / 100f).coerceIn(1f, 2f) else 1f
        volumeBoostAudioProcessor.setGainLinear(boostGain)
        val vol = if (isMuted) 0f else (volumePercent / 100f).coerceIn(0f, 1f)
        runOnMain {
            player?.volume = vol
            _state.update { it.copy(volume = volumePercent, muted = isMuted) }
        }
    }

    private fun completeLoadTerminal(status: PlaybackStatus) {
        loadTerminalDeferred?.let { d -> if (!d.isCompleted) d.complete(status) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    companion object {
        internal fun resolveDv7TransformMode(hdrCaps: DisplayHdrCapabilities, doviAvailable: Boolean): Dv7TransformMode = when {
            hdrCaps.canDecodeDv7Hardware -> Dv7TransformMode.NONE
            hdrCaps.canDecodeDv81Hardware && doviAvailable -> Dv7TransformMode.CONVERT_TO_DV81
            else -> Dv7TransformMode.STRIP_TO_HDR10
        }
    }
}
