package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoRendererEventListener
import kotlinx.coroutines.CancellationException
import androidx.media3.common.ParserException
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalAudioSource
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.HdrInfo
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.core.subtitle.UvuSubtitleRenderer
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 增强型 AndroidX Media3 `1.11.2` 主播放内核（承担 ~95%+ 播放）：
 * - `MediaCodec -> SurfaceView -> HWC` 零拷贝硬解直出 HDR10 / HLG / DV 8.1 / DV 7（实时 `libdovi` P7→8.1 或安全回退 HDR10）/ 硬件支持的 DV 5；
 * - 集成 `UvuFfmpegAudioRenderer`（复用 AAR 内 FFmpeg 9.0.2 解码 AC3/EAC3/TrueHD/DTS/FLAC/Opus/Vorbis/ALAC）+ HDMI IEC61937 直通 + `DelayAudioProcessor`；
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
    private val onCompatibilityFallbackRequired: ((reason: String, profile: MpvLaunchProfile, loadStillAwaitingTerminal: Boolean) -> Unit)? = null,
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
    private val externalSubChannel = kotlinx.coroutines.channels.Channel<PendingExternalSubRequest>(
        kotlinx.coroutines.channels.Channel.UNLIMITED,
    )

    val subtitleEngine: SubtitleEngine = SubtitleEngine(
        context = context.applicationContext,
        isConstrainedMemory = platformInfo.isConstrainedMemoryDevice,
        appLogger = appLogger,
    )

    init {
        scope.launch(Dispatchers.IO) {
            for (req in externalSubChannel) {
                processExternalSubtitleRequest(req)
            }
        }
    }

    private val delayAudioProcessor = DelayAudioProcessor()
    private val volumeBoostAudioProcessor = VolumeBoostAudioProcessor()
    private val isConstrained = platformInfo.isConstrainedMemoryDevice
    @Volatile private var smoothedAvSyncMs: Double? = null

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
    @Volatile private var currentConfig: PlayerConfig = PlayerConfig()
    @Volatile private var audioDelayMs: Long = 0L
    @Volatile private var playbackRate: Float = 1.0f
    @Volatile private var volumePercent: Int = 100
    @Volatile private var isMuted: Boolean = false
    @Volatile private var hasRenderedFirstFrame: Boolean = false
    @Volatile private var currentVideoDecoderName: String? = null
    @Volatile private var currentVideoIsHw: Boolean = true
    @Volatile private var currentAudioDecoderName: String? = null
    @Volatile private var currentAudioPassthrough: Boolean = false
    @Volatile private var lastDiagDecoderKey: String = ""
    @Volatile private var currentAudioCodecName: String? = null
    @Volatile private var currentAudioSampleRate: Int = 0
    @Volatile private var currentAudioChannels: Int = 0
    @Volatile private var currentAudioBitrate: Int = 0
    @Volatile private var currentVideoBitrate: Int = 0
    @Volatile private var currentVideoFps: Double = 0.0
    @Volatile private var currentVideoCodec: String? = null
    @Volatile private var currentColorInfo: ColorInfo? = null
    @Volatile private var currentDvProfile: Int? = null
    @Volatile private var currentRotation: Int = 0
    @Volatile private var currentSar: Float = 1.0f
    @Volatile private var currentVideoW: Int = 0
    @Volatile private var currentVideoH: Int = 0
    @Volatile private var droppedFramesTotal: Int = 0
    @Volatile private var released: Boolean = false
    private val releaseRequested = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()

    private val loadGeneration = AtomicLong(0L)
    private val fallbackNotifiedForLoad = AtomicBoolean(false)
    private val observedCrossOriginRedirect = AtomicBoolean(false)
    @Volatile private var activeDv7TransformMode: Dv7TransformMode = Dv7TransformMode.NONE
    @Volatile private var webDavRefreshAttempts: Int = 0
    @Volatile private var webDavRefreshWindowStartMs: Long = 0L
    @Volatile private var loadTerminalDeferred: CompletableDeferred<PlaybackStatus>? = null
    private var heartbeatJob: Job? = null
    private var fontExtractionJob: Job? = null

    // Track index map for Media3 TrackGroup switching
    private data class TrackGroupRef(val groupIndex: Int, val trackIndex: Int, val group: Tracks.Group)
    private val videoTrackRefs = LinkedHashMap<Int, TrackGroupRef>()
    private val audioTrackRefs = LinkedHashMap<Int, TrackGroupRef>()
    private val subtitleTrackRefs = LinkedHashMap<Int, TrackGroupRef>()

    private val frameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, _, _ ->
        val speed = _state.value.rate
        _frameClockAnchor.value = FrameClockAnchor(
            presentationTimeUs = presentationTimeUs,
            releaseTimeNs = releaseTimeNs,
            speed = speed,
            recordedMonoNs = SystemClock.elapsedRealtimeNanos(),
        )
    }

    private val videoEventListener = object : VideoRendererEventListener {
        override fun onVideoDecoderInitialized(
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            currentVideoDecoderName = decoderName
            currentVideoIsHw = !AndroidPlatformInfo.isSoftwareOnlyCodecName(decoderName)
            publishMediaInfoSnapshot()
        }

        override fun onVideoInputFormatChanged(
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            currentVideoCodec = normalizeCodecLabel(format.sampleMimeType, format.codecs)
            currentVideoBitrate = format.bitrate.coerceAtLeast(0)
            if (format.frameRate > 0f) currentVideoFps = format.frameRate.toDouble()
            if (format.width > 0) currentVideoW = format.width
            if (format.height > 0) currentVideoH = format.height
            if (format.pixelWidthHeightRatio > 0f) currentSar = format.pixelWidthHeightRatio
            currentRotation = format.rotationDegrees
            currentColorInfo = format.colorInfo
            inferDvProfileFromFormat(format)?.let { currentDvProfile = it }
            updateHdrOverlayDimmer()
            publishMediaInfoSnapshot()
        }

        override fun onDroppedFrames(count: Int, elapsedMs: Long) {
            droppedFramesTotal += count
        }

        override fun onVideoDisabled(counters: DecoderCounters) = Unit
    }

    private val audioEventListener = object : AudioRendererEventListener {
        override fun onAudioDecoderInitialized(
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            currentAudioDecoderName = decoderName
            currentAudioPassthrough = false
            publishMediaInfoSnapshot()
        }

        override fun onAudioInputFormatChanged(
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            currentAudioCodecName = normalizeCodecLabel(format.sampleMimeType, format.codecs)
            currentAudioBitrate = format.bitrate.coerceAtLeast(0)
            if (format.sampleRate > 0) currentAudioSampleRate = format.sampleRate
            if (format.channelCount > 0) currentAudioChannels = format.channelCount
            publishMediaInfoSnapshot()
        }

        override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
            currentAudioPassthrough = audioTrackConfig.encoding != C.ENCODING_PCM_16BIT &&
                audioTrackConfig.encoding != C.ENCODING_PCM_FLOAT &&
                audioTrackConfig.encoding != C.ENCODING_PCM_24BIT &&
                audioTrackConfig.encoding != C.ENCODING_PCM_32BIT
            publishMediaInfoSnapshot()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            val durationMs = p.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: _state.value.durationMs
            val playWhenReady = p.playWhenReady

            when (playbackState) {
                Player.STATE_IDLE -> Unit
                Player.STATE_BUFFERING -> {
                    val curStatus = _state.value.status
                    val nextStatus = when {
                        curStatus == PlaybackStatus.LOADING || !hasRenderedFirstFrame -> PlaybackStatus.LOADING
                        playWhenReady -> PlaybackStatus.PLAYING
                        else -> PlaybackStatus.PAUSED
                    }
                    _state.update {
                        it.copy(
                            status = nextStatus,
                            durationMs = durationMs,
                            paused = !playWhenReady,
                            buffering = true,
                            eof = false,
                        )
                    }
                }
                Player.STATE_READY -> {
                    val nextStatus = if (playWhenReady) PlaybackStatus.PLAYING else PlaybackStatus.READY
                    _state.update {
                        it.copy(
                            status = nextStatus,
                            durationMs = durationMs,
                            paused = !playWhenReady,
                            buffering = false,
                            eof = false,
                            error = null,
                        )
                    }
                    completeLoadTerminal(PlaybackStatus.READY)
                    publishMediaInfoSnapshot()
                }
                Player.STATE_ENDED -> {
                    _state.update {
                        it.copy(
                            status = PlaybackStatus.ENDED,
                            durationMs = durationMs,
                            paused = true,
                            buffering = false,
                            eof = true,
                        )
                    }
                    completeLoadTerminal(PlaybackStatus.ENDED)
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val p = player ?: return
            val stateVal = p.playbackState
            if (stateVal == Player.STATE_READY || stateVal == Player.STATE_BUFFERING) {
                _state.update { cur ->
                    val nextStatus = when {
                        stateVal == Player.STATE_BUFFERING && !hasRenderedFirstFrame -> PlaybackStatus.LOADING
                        playWhenReady -> PlaybackStatus.PLAYING
                        else -> PlaybackStatus.PAUSED
                    }
                    cur.copy(
                        status = nextStatus,
                        paused = !playWhenReady,
                        buffering = stateVal == Player.STATE_BUFFERING,
                    )
                }
            }
        }

        override fun onRenderedFirstFrame() {
            hasRenderedFirstFrame = true
            emitDecoderDiagIfChanged()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                currentVideoW = videoSize.width
                currentVideoH = videoSize.height
                // Media3 VideoSize.width/height 已包含解码器/Surface 应用的旋转，必须同步为未应用旋转角（通常 0）以防二次交换宽高
                @Suppress("DEPRECATION")
                currentRotation = videoSize.unappliedRotationDegrees
                if (videoSize.pixelWidthHeightRatio > 0f) {
                    currentSar = videoSize.pixelWidthHeightRatio
                }
                publishMediaInfoSnapshot()
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            val lines = cueGroup.cues.flatMap { cue ->
                cue.text?.toString()
                    ?.split('\n')
                    .orEmpty()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
            }
            subtitleEngine.onFallbackTextCues(lines)
        }

        override fun onTracksChanged(tracks: Tracks) {
            rebuildTracksSnapshot(tracks)

            // 防漏网安全网（覆盖 .ts / .m2ts 等未播前探测流）：仅 AUTO 模式且非单次强制 Media3 且首帧前检出不兼容流时移交兼容核
            if (enginePreferenceProvider() == EnginePreference.AUTO &&
                !suppressAutoFallbackProvider() &&
                !hasRenderedFirstFrame &&
                !fallbackNotifiedForLoad.get()
            ) {
                val incompatible = detectRuntimeIncompatibleTrack(tracks)
                if (incompatible != null && fallbackNotifiedForLoad.compareAndSet(false, true)) {
                    val (reason, profile) = incompatible
                    val stillAwaiting = loadTerminalDeferred?.isCompleted == false
                    appLogger?.appEvent("Media3", "Pre-first-frame fallback -> MPV ($profile, awaiting=$stillAwaiting): $reason", LogLevel.INFO)
                    onCompatibilityFallbackRequired?.invoke(reason, profile, stillAwaiting)
                    return
                }
            }

            updateHdrOverlayDimmer()
            publishMediaInfoSnapshot()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _state.update { it.copy(rate = playbackParameters.speed) }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (tryRecoverExpiredRedirectSource(error)) {
                return
            }
            val msg = buildUserErrorMessage(error)
            appLogger?.appEvent("Media3", "PlaybackException(${error.errorCodeName}): ${error.message}", LogLevel.ERROR)
            _state.update {
                it.copy(
                    status = PlaybackStatus.ERROR,
                    paused = true,
                    buffering = false,
                    error = msg,
                )
            }
            completeLoadTerminal(PlaybackStatus.ERROR)
        }
    }

    override fun needsInit(): Boolean = player == null || released

    override fun init(config: PlayerConfig) {
        currentConfig = config
        released = false
        runOnMain {
            if (player != null) return@runOnMain
            buildExoPlayerLocked()
            applySubtitleConfigFromPlayerConfig(config)
            startPositionHeartbeatLocked()
        }
    }

    override fun applyRuntimeConfig(config: PlayerConfig) {
        currentConfig = config
        applySubtitleConfigFromPlayerConfig(config)
        runOnMain {
            player?.setVideoChangeFrameRateStrategy(resolveFrameRateStrategy())
        }
    }

    override fun attachSurface(surface: Surface) {
        attachedSurface = surface
        _surfaceAttached.value = true
        runOnMain {
            player?.setVideoSurface(surface)
        }
    }

    override fun updateSurfaceSize(width: Int, height: Int) {
        // ExoPlayer automatically handles SurfaceView dimensions; SubtitleOverlayView tracks size directly.
    }

    override fun detachSurface() {
        attachedSurface = null
        _surfaceAttached.value = false
        runOnMain {
            player?.clearVideoSurface()
        }
    }

    override fun detachSurface(surface: Surface) {
        if (attachedSurface !== surface) return
        attachedSurface = null
        _surfaceAttached.value = false
        runOnMain {
            player?.clearVideoSurface(surface)
        }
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
        withContext(Dispatchers.IO) {
            runCatching { oldSmb?.close() }
        }
        subtitleEngine.resetForNewMedia()
    }

    override fun releaseAsync(): Deferred<Unit> {
        if (!releaseRequested.compareAndSet(false, true)) {
            return releaseDone
        }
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
                player?.let { p ->
                    p.removeListener(playerListener)
                    p.clearVideoFrameMetadataListener(frameMetadataListener)
                    p.clearVideoSurface()
                    p.stop()
                    p.release()
                }
                player = null
                trackSelector = null
                builtPassthroughMode = null
                attachedSurface = null
                _surfaceAttached.value = false
                subtitleEngine.close()
            } finally {
                if (oldSmb != null) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            runCatching { oldSmb.close() }
                        } finally {
                            releaseDone.complete(Unit)
                            scope.cancel()
                        }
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
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 主线程同步释放 ExoPlayer 防止 runBlocking 死锁，并在 IO 线程排空旧 SMB 连接
            releaseAsync()
        } else {
            runBlocking { releaseAsync().await() }
        }
    }

    override fun load(source: PlaybackMediaSource) {
        val gen = loadGeneration.incrementAndGet()
        subSwitchSeq.incrementAndGet()
        fallbackNotifiedForLoad.set(false)
        observedCrossOriginRedirect.set(false)
        webDavRefreshAttempts = 0
        webDavRefreshWindowStartMs = 0L
        hasRenderedFirstFrame = false
        droppedFramesTotal = 0
        currentSource = source
        currentVideoDecoderName = null
        currentVideoIsHw = true
        currentVideoCodec = null
        currentVideoBitrate = 0
        currentVideoFps = 0.0
        currentVideoW = 0
        currentVideoH = 0
        currentRotation = 0
        currentSar = 1.0f
        currentAudioDecoderName = null
        currentAudioCodecName = null
        currentAudioPassthrough = false
        currentAudioSampleRate = 0
        currentAudioChannels = 0
        currentAudioBitrate = 0
        // 切集/重加载时与 MPV 对齐清零音频延迟，防止延迟串集且破坏下一集 HDMI 音频直通
        audioDelayMs = 0L
        delayAudioProcessor.setDelayMs(0L)
        currentColorInfo = null
        currentDvProfile = null
        lastDiagDecoderKey = ""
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

        val deferred = CompletableDeferred<PlaybackStatus>()
        loadTerminalDeferred = deferred

        _state.update {
            it.copy(
                status = PlaybackStatus.LOADING,
                durationMs = 0L,
                paused = true,
                buffering = true,
                eof = false,
                error = null,
            )
        }

        scope.launch {
            if (oldSmb != null) {
                withContext(Dispatchers.IO) { runCatching { oldSmb.close() } }
            }
            if (gen != loadGeneration.get() || released) return@launch

            // 1. 优先复用 EpisodeLoader 播前探测结果（零二次 SMB/HTTP 往返），仅缺失时补探测；按需启动 MKV 字体提取
            val preProbed = source.probeResult
            val probeResult = if (preProbed != null) {
                val attOff = preProbed.attachmentsOffset
                val attSize = preProbed.attachmentsSize
                if (attOff != null && attSize != null && attSize > 0L) {
                    launchAsyncMkvFontExtraction(source, attOff, attSize, gen)
                }
                preProbed
            } else {
                withContext(Dispatchers.IO) {
                    runCatching { probeSourceAndStartFontLoader(source, gen) }.getOrNull()
                }
            }
            if (gen != loadGeneration.get() || released) return@launch

            if (probeResult != null) {
                if (probeResult.chapters.isNotEmpty()) {
                    _chapters.value = probeResult.chapters
                }
                probeResult.dolbyVisionProfile?.let { currentDvProfile = it }
            }

            // 不依赖播前探测结果（覆盖 TS/M2TS/超时流，且非 DV7 轨在 format() 零拷贝直通）；
            // 仅当设备支持 DV8.1 且不支持原生 DV7 硬解时才探测 libdovi 可用性（避免在非 DV8.1 设备上无谓加载 libdovi.so）
            val hdrCaps = platformInfo.hdrCapabilities
            val needsDovi = !hdrCaps.canDecodeDv7Hardware && hdrCaps.canDecodeDv81Hardware
            val dv7Mode = resolveDv7TransformMode(
                hdrCaps = hdrCaps,
                doviAvailable = if (needsDovi) UvuDoviBridge.isAvailable() else false,
            )
            if (probeResult?.dolbyVisionProfile == 7 && dv7Mode != Dv7TransformMode.NONE) {
                appLogger?.appEvent("Media3", "DV Profile 7 detected -> transform mode=$dv7Mode", LogLevel.INFO)
            }

            try {
                // 若用户切换了 HDMI 音频直通模式，重建 ExoPlayer 使 DefaultAudioSink 立即生效
                val currentPtMode = passthroughModeProvider()
                if (player != null && builtPassthroughMode != currentPtMode) {
                    releaseExoPlayerOnlyOnMain()
                }

                val exo = player ?: buildExoPlayerLocked()
                activeDv7TransformMode = dv7Mode
                val mediaSource = createConfiguredMediaSource(source, gen, dv7Mode)
                if (mediaSource == null) {
                    val errMsg = context.localizedStringOrFallback(
                        R.string.player_err_load_source,
                        "Failed to create media source",
                    )
                    _state.update {
                        it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false, paused = true)
                    }
                    deferred.complete(PlaybackStatus.ERROR)
                    return@launch
                }

                exo.setVideoChangeFrameRateStrategy(resolveFrameRateStrategy())
                exo.playWhenReady = false
                exo.setMediaSource(mediaSource)
                exo.prepare()
                attachedSurface?.let { s ->
                    if (s.isValid) exo.setVideoSurface(s)
                }
            } catch (cancelled: CancellationException) {
                deferred.complete(PlaybackStatus.ERROR)
                throw cancelled
            } catch (err: Throwable) {
                val errMsg = err.message?.takeIf { it.isNotBlank() } ?: context.localizedStringOrFallback(
                    R.string.player_err_load_source,
                    "Failed to load media source",
                )
                _state.update {
                    it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false, paused = true)
                }
                deferred.complete(PlaybackStatus.ERROR)
            }
        }
    }

    @Volatile private var activeExternalAudioLabels: List<String> = emptyList()
    @Volatile private var externalAudioAutoSelectedGen: Long = -1L

    private fun createConfiguredMediaSource(
        source: PlaybackMediaSource,
        gen: Long,
        dv7Mode: Dv7TransformMode,
    ): MediaSource? {
        val dataSourceFactory = buildDataSourceFactory(source, gen) ?: return null
        val extractorsFactory = UvUExtractorsFactory(dv7TransformMode = dv7Mode)
        val errorPolicy = UvuLoadErrorHandlingPolicy(
            sourceKind = source.sourceKind,
            isRedirectedOrStarted = { observedCrossOriginRedirect.get() || hasRenderedFirstFrame },
        )
        @Suppress("DEPRECATION")
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(errorPolicy)
            .experimentalParseSubtitlesDuringExtraction(false)
        val uri = resolveMediaUri(source)
        val mediaItem = MediaItem.Builder().setUri(uri).build()
        val mainMediaSource = mediaSourceFactory.createMediaSource(mediaItem)

        if (source.externalAudioTracks.isEmpty()) {
            activeExternalAudioLabels = emptyList()
            return mainMediaSource
        }

        val mergedSources = ArrayList<MediaSource>(1 + source.externalAudioTracks.size)
        val mergedLabels = ArrayList<String>(source.externalAudioTracks.size)
        mergedSources += mainMediaSource

        for (audio in source.externalAudioTracks) {
            val built = buildExternalAudioMediaSource(
                mainSource = source,
                audio = audio,
                extractorsFactory = extractorsFactory,
                errorPolicy = errorPolicy,
            )
            if (built != null) {
                mergedSources += built
                mergedLabels += audio.displayName
            }
        }
        activeExternalAudioLabels = mergedLabels
        if (mergedSources.size == 1) {
            return mainMediaSource
        }
        // 严禁 clipDurations = true（多 Period / 动态窗口 HLS·DASH 上会触发 IllegalClippingException 炸毁主视频）
        return MergingMediaSource(
            /* adjustPeriodTimeOffsets = */ true,
            /* clipDurations = */ false,
            *mergedSources.toTypedArray(),
        )
    }

    private fun buildExternalAudioMediaSource(
        mainSource: PlaybackMediaSource,
        audio: ExternalAudioSource,
        extractorsFactory: UvUExtractorsFactory,
        errorPolicy: LoadErrorHandlingPolicy,
    ): MediaSource? {
        val isHttp = audio.uriOrPath.startsWith("http://", ignoreCase = true) ||
            audio.uriOrPath.startsWith("https://", ignoreCase = true)
        if (!isHttp) {
            val readable = if (!audio.contentUri.isNullOrBlank()) {
                runCatching {
                    context.contentResolver.openAssetFileDescriptor(Uri.parse(audio.contentUri), "r")?.use { true } == true
                }.getOrDefault(false)
            } else {
                val path = if (audio.uriOrPath.startsWith("file://", ignoreCase = true)) {
                    runCatching { Uri.parse(audio.uriOrPath).path }.getOrNull()
                } else {
                    audio.uriOrPath
                }
                path != null && File(path).let { it.isFile && it.canRead() }
            }
            if (!readable) {
                appLogger?.appEvent("Media3", "Skipped unreadable external audio track: ${audio.displayName}", LogLevel.WARN)
                return null
            }
        }
        val audioDsFactory: DataSource.Factory = if (isHttp) {
            val sameOrigin = ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainSource.url, audio.uriOrPath)
            val safeHeaders = if (sameOrigin) audio.headers else emptyMap()
            PlaybackOkHttpFactory.createDataSourceFactory(
                initialUrl = audio.uriOrPath,
                headers = safeHeaders,
                redirectPolicy = if (safeHeaders.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW,
                allowInsecureTls = sameOrigin && mainSource.allowInsecureTls,
            )
        } else {
            DefaultDataSource.Factory(context)
        }
        val raw = audio.contentUri?.takeIf { it.isNotBlank() } ?: audio.uriOrPath
        val audioUri = if (raw.startsWith("/")) Uri.fromFile(File(raw)) else Uri.parse(raw)
        @Suppress("DEPRECATION")
        val factory = DefaultMediaSourceFactory(audioDsFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(errorPolicy)
            .experimentalParseSubtitlesDuringExtraction(false)
        return runCatching {
            factory.createMediaSource(MediaItem.Builder().setUri(audioUri).build())
        }.onFailure { err ->
            appLogger?.appEvent("Media3", "Failed to build external audio source (${audio.displayName}): ${err.message}", LogLevel.WARN)
        }.getOrNull()
    }

    /**
     * WebDAV 302 签名直链过期有界原地续链：
     * 当跨源 CDN 返回 401/403/410 导致 ExoPlayer 抛错时，从规范原始 WebDAV URL 重建 MediaSource 并在当前进度原地续播
     * （不重置 SubtitleEngine 与扩展会话，60 秒窗口内最多重试 2 次防死循环）。
     */
    private fun tryRecoverExpiredRedirectSource(error: PlaybackException): Boolean {
        val exo = player ?: return false
        val source = currentSource ?: return false
        if (source.sourceKind != MediaSourceKind.WEBDAV) return false
        val httpError = findInvalidResponseCodeException(error) ?: return false
        if (httpError.responseCode !in EXPIRED_SIGNED_LINK_STATUS_CODES) return false
        if (!observedCrossOriginRedirect.get() && !hasRenderedFirstFrame) return false

        val now = SystemClock.elapsedRealtime()
        if (now - webDavRefreshWindowStartMs > WEBDAV_REFRESH_WINDOW_MS) {
            webDavRefreshWindowStartMs = now
            webDavRefreshAttempts = 0
        }
        if (webDavRefreshAttempts >= MAX_WEBDAV_REFRESH_ATTEMPTS) return false
        webDavRefreshAttempts += 1

        val resumePosMs = maxOf(exo.currentPosition, _position.value).coerceAtLeast(0L)
        val wasPlaying = exo.playWhenReady
        val gen = loadGeneration.get()
        val refreshedSource = createConfiguredMediaSource(source, gen, activeDv7TransformMode) ?: return false

        appLogger?.appEvent(
            "Media3",
            "WebDAV 302 CDN link expired (HTTP ${httpError.responseCode}), refreshing from canonical URL at ${resumePosMs}ms (attempt=$webDavRefreshAttempts/$MAX_WEBDAV_REFRESH_ATTEMPTS)",
            LogLevel.INFO,
        )
        _state.update { it.copy(buffering = true, error = null) }
        exo.setMediaSource(refreshedSource, resumePosMs)
        exo.playWhenReady = wasPlaying
        exo.prepare()
        return true
    }

    private fun findInvalidResponseCodeException(error: Throwable?): HttpDataSource.InvalidResponseCodeException? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur
            cur = cur.cause
            depth++
        }
        return null
    }

    override suspend fun awaitCurrentLoadTerminal(): PlaybackStatus {
        val d = loadTerminalDeferred ?: return _state.value.status
        return d.await()
    }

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

    override fun pause() {
        runOnMain {
            player?.playWhenReady = false
        }
    }

    override fun seekTo(positionMs: Long, exact: Boolean) {
        val clamped = positionMs.coerceAtLeast(0L)
        runOnMain {
            val p = player ?: return@runOnMain
            _frameClockAnchor.value = null
            p.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            p.seekTo(clamped)
            _position.value = clamped
            if (_state.value.eof) {
                _state.update { it.copy(eof = false) }
            }
            subtitleEngine.onSeek(clamped)
        }
    }

    override fun setVolume(volume: Int) {
        volumePercent = volume.coerceIn(0, 200)
        applyEffectiveVolume()
    }

    override fun setMuted(muted: Boolean) {
        isMuted = muted
        applyEffectiveVolume()
    }

    override fun setNightAudioDrc(enabled: Boolean) {
        volumeBoostAudioProcessor.setNightDrcEnabled(enabled)
    }

    override fun setRate(rate: Float) {
        val clamped = rate.coerceIn(0.25f, 8.0f)
        playbackRate = clamped
        runOnMain {
            player?.setPlaybackSpeed(clamped)
        }
    }

    override fun forceError(message: String) {
        runOnMain {
            player?.stop()
            _state.update {
                it.copy(
                    status = PlaybackStatus.ERROR,
                    paused = true,
                    buffering = false,
                    error = message,
                )
            }
            completeLoadTerminal(PlaybackStatus.ERROR)
        }
    }

    override fun setAudioTrack(id: Int) {
        runOnMain {
            val selector = trackSelector ?: return@runOnMain
            val ref = audioTrackRefs[id] ?: return@runOnMain
            val params = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
            selector.parameters = params
        }
    }

    override fun setVideoTrack(id: Int) {
        runOnMain {
            val selector = trackSelector ?: return@runOnMain
            val ref = videoTrackRefs[id] ?: return@runOnMain
            val params = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                .build()
            selector.parameters = params
        }
    }

    override fun setSubtitleTrack(id: Int) {
        runOnMain {
            val selector = trackSelector ?: return@runOnMain
            val loadGen = loadGeneration.get()
            val switchSeq = subSwitchSeq.incrementAndGet()
            if (id <= 0) {
                subtitleEngine.selectEmbeddedOrOff(enabled = false)
                selector.parameters = selector.buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                refreshTracksExternalSelection()
                return@runOnMain
            }
            if (id >= SubtitleEngine.EXTERNAL_TRACK_ID_BASE) {
                // 外挂字幕轨：仅在成功打开后再关闭内封文本渲染器并刷新轨道，避免失败导致字幕全失
                scope.launch(Dispatchers.IO) {
                    val ok = subtitleEngine.selectExternalTrack(id)
                    if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@launch
                    if (ok) {
                        val pos = _position.value
                        subtitleEngine.onSeek(pos)
                        withContext(Dispatchers.Main.immediate) {
                            if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@withContext
                            trackSelector?.let { sel ->
                                sel.parameters = sel.buildUponParameters()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                            }
                            refreshTracksExternalSelection()
                        }
                    } else {
                        _userMessages.tryEmit(
                            context.localizedStringOrFallback(
                                R.string.player_msg_ext_sub_switch_failed,
                                "Failed to switch external subtitle",
                            ),
                        )
                    }
                }
                return@runOnMain
            }
            // 切回内封字幕轨
            subtitleEngine.selectEmbeddedOrOff(enabled = true)
            val ref = subtitleTrackRefs[id]
            if (ref != null) {
                selector.parameters = selector.buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                    .build()
            }
            refreshTracksExternalSelection()
        }
    }

    override fun addExternalSubtitle(
        source: ExternalSubtitleSource,
        selectImmediately: Boolean,
        silent: Boolean,
    ) {
        if (released) return
        val loadGen = loadGeneration.get()
        val mediaGen = subtitleEngine.currentMediaGeneration()
        val switchSeq = if (selectImmediately) subSwitchSeq.incrementAndGet() else null
        externalSubChannel.trySend(
            PendingExternalSubRequest(
                source = source,
                selectImmediately = selectImmediately,
                silent = silent,
                loadGen = loadGen,
                mediaGen = mediaGen,
                switchSeq = switchSeq,
            ),
        )
    }

    private suspend fun processExternalSubtitleRequest(req: PendingExternalSubRequest) {
        val source = req.source
        val loadGen = req.loadGen
        val switchSeq = req.switchSeq
        if (!req.selectImmediately) {
            // 仅注册入轨，绝不自增或比对 subSwitchSeq，避免并发挂载多条外部字幕时前序轨被静默丢弃
            if (loadGen != loadGeneration.get() || released) return
            val newId = subtitleEngine.addExternalSubtitle(
                source = source,
                selectImmediately = false,
                expectedMediaGeneration = req.mediaGen,
            )
            if (loadGen != loadGeneration.get() || released) return
            if (newId == null) {
                if (!req.silent) {
                    _userMessages.tryEmit(
                        context.localizedStringOrFallback(
                            R.string.player_toast_sub_load_failed,
                            "Failed to load subtitle: ${source.displayName}",
                            source.displayName,
                        ),
                    )
                }
                appLogger?.appEvent("Media3", "External subtitle failed to register (${source.displayName})", LogLevel.WARN)
                return
            }
            withContext(Dispatchers.Main.immediate) {
                if (loadGen != loadGeneration.get() || released) return@withContext
                refreshTracksExternalSelection()
            }
            appLogger?.appEvent("Media3", "External subtitle registered silently (id=$newId, name=${source.displayName})", LogLevel.INFO)
            return
        }
        if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return
        val newId = subtitleEngine.addExternalSubtitle(
            source = source,
            selectImmediately = true,
            expectedMediaGeneration = req.mediaGen,
        )
        if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return
        if (newId == null) {
            if (!req.silent) {
                _userMessages.tryEmit(
                    context.localizedStringOrFallback(
                        R.string.player_toast_sub_load_failed,
                        "Failed to load subtitle: ${source.displayName}",
                        source.displayName,
                    ),
                )
            }
            appLogger?.appEvent("Media3", "External subtitle failed to open (${source.displayName})", LogLevel.WARN)
            return
        }
        val pos = _position.value
        subtitleEngine.onSeek(pos)
        withContext(Dispatchers.Main.immediate) {
            if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@withContext
            trackSelector?.let { sel ->
                sel.parameters = sel.buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            refreshTracksExternalSelection()
        }
        if (!req.silent) {
            _userMessages.tryEmit(
                context.localizedStringOrFallback(
                    R.string.player_msg_sub_loaded,
                    "Subtitle loaded: ${source.displayName}",
                    source.displayName,
                ),
            )
        }
        appLogger?.appEvent("Media3", "External subtitle loaded (id=$newId, name=${source.displayName})", LogLevel.INFO)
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
            if (ok) {
                _userMessages.tryEmit(
                    context.localizedStringOrFallback(
                        R.string.player_msg_sec_sub_loaded,
                        "Secondary subtitle loaded: ${source.displayName}",
                        source.displayName,
                    ),
                )
            } else {
                _userMessages.tryEmit(
                    context.localizedStringOrFallback(
                        R.string.player_toast_sec_sub_load_failed,
                        "Failed to load secondary subtitle: ${source.displayName}",
                        source.displayName,
                    ),
                )
            }
        }
    }

    override fun applySubtitleStyle(style: SubtitleStyleConfig) {
        subtitleEngine.applyStyle(style)
        updateHdrOverlayDimmer(style.hdrBrightness)
    }

    override fun setSubtitleDelayMs(delayMs: Long) {
        subtitleEngine.setDelayMs(delayMs)
    }

    override fun setAudioDelayMs(delayMs: Long) {
        val prev = audioDelayMs
        audioDelayMs = delayMs
        delayAudioProcessor.setDelayMs(delayMs)
        if (delayMs != 0L && currentAudioPassthrough && prev == 0L) {
            _userMessages.tryEmit(
                context.localizedStringOrFallback(
                    R.string.player_msg_audio_delay_passthrough_note,
                    "Audio delay applied (passthrough tracks will apply delay as PCM after switching)",
                ),
            )
        }
    }

    override fun setVideoAspectMode(mode: VideoAspectMode) {
        // Video scaling handled cleanly at Plane 0 container + SubtitleOverlayView geometry
    }

    override fun setVideoZoom(zoomFactor: Float) {
        // Handled at Plane 0 container + SubtitleOverlayView geometry
    }

    override suspend fun readLiveStats(): LivePlaybackStats = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext LivePlaybackStats()
        val bufSec = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)) / 1000.0
        val avSync = computeHonestAvSyncMs(p)
        LivePlaybackStats(
            fps = currentVideoFps.takeIf { it > 0.0 },
            droppedFrames = droppedFramesTotal,
            avSyncMs = avSync,
            cacheSeconds = bufSec,
            cacheUsedBytes = null,
        )
    }

    private fun computeHonestAvSyncMs(p: ExoPlayer): Double? {
        if (!p.isPlaying || p.playbackState != Player.STATE_READY) {
            smoothedAvSyncMs = null
            return null
        }
        val anchor = _frameClockAnchor.value ?: return null
        val elapsedSinceAnchorNs = SystemClock.elapsedRealtimeNanos() - anchor.recordedMonoNs
        if (elapsedSinceAnchorNs < 0L || elapsedSinceAnchorNs > 2_000_000_000L) return null
        val projectedVideoMs = (anchor.presentationTimeUs / 1000.0) +
            ((elapsedSinceAnchorNs / 1_000_000.0) * anchor.speed.toDouble())
        val rawDeltaMs = projectedVideoMs - p.currentPosition.toDouble()
        if (kotlin.math.abs(rawDeltaMs) > 2_000.0) return null
        val prev = smoothedAvSyncMs
        val next = if (prev == null) rawDeltaMs else (prev * 0.7 + rawDeltaMs * 0.3)
        smoothedAvSyncMs = next
        return next
    }

    // ==================== Internal ExoPlayer Construction ====================

    private fun releaseExoPlayerOnlyOnMain() {
        player?.let { p ->
            p.removeListener(playerListener)
            p.clearVideoFrameMetadataListener(frameMetadataListener)
            p.clearVideoSurface()
            p.stop()
            p.release()
        }
        player = null
        trackSelector = null
        builtPassthroughMode = null
    }

    private fun buildExoPlayerLocked(): ExoPlayer {
        builtPassthroughMode = passthroughModeProvider()
        val selector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTunnelingEnabled(false) // ASS 字幕需读取帧时间戳且兼容所有电视 HWC
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(false)
                .build()
        }
        trackSelector = selector

        val targetBufferBytes = if (isConstrained) 20 * 1024 * 1024 else 64 * 1024 * 1024
        val minBufMs = if (isConstrained) 15_000 else 20_000
        val maxBufMs = if (isConstrained) 30_000 else 50_000
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBufMs, maxBufMs, 1_500, 3_000)
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderersFactory = UvURenderersFactory()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            // 维持 AudioFocusController + PlaybackIntent 为唯一音频焦点仲裁者
            .setAudioAttributes(audioAttrs, /* handleAudioFocus = */ false)
            .build()

        exo.setVideoChangeFrameRateStrategy(resolveFrameRateStrategy())
        exo.addListener(playerListener)
        exo.setVideoFrameMetadataListener(frameMetadataListener)
        player = exo
        applyEffectiveVolume()
        if (playbackRate != 1.0f) {
            exo.setPlaybackSpeed(playbackRate)
        }
        return exo
    }

    private inner class UvURenderersFactory : DefaultRenderersFactory(context) {
        init {
            setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
            setEnableDecoderFallback(true)
        }

        @Suppress("DEPRECATION")
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            val builder = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(true)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(delayAudioProcessor, volumeBoostAudioProcessor))

            when (passthroughModeProvider()) {
                AudioPassthroughMode.OFF -> {
                    builder.setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                }
                AudioPassthroughMode.FORCE -> {
                    val forcedEncodings = intArrayOf(
                        C.ENCODING_AC3,
                        C.ENCODING_E_AC3,
                        C.ENCODING_E_AC3_JOC,
                        C.ENCODING_DTS,
                        C.ENCODING_DTS_HD,
                        C.ENCODING_DOLBY_TRUEHD,
                    )
                    builder.setAudioCapabilities(AudioCapabilities(forcedEncodings, 8))
                }
                AudioPassthroughMode.AUTO -> Unit // DefaultAudioSink.Builder(context) 自动探测 HDMI 能力
            }
            return builder.build()
        }

        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            val combinedListener = CompositeVideoListener(eventListener, videoEventListener)
            super.buildVideoRenderers(
                context,
                extensionRendererMode,
                mediaCodecSelector,
                true,
                eventHandler,
                combinedListener,
                allowedVideoJoiningTimeMs,
                out,
            )
        }

        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>,
        ) {
            val combinedListener = CompositeAudioListener(eventListener, audioEventListener)
            // 先挂 FFmpeg 软解渲染器（当 HDMI 直通开启且 AudioSink 支持该编码时，它会自动退让给紧随其后的 MediaCodecAudioRenderer 直通）
            out.add(
                UvuFfmpegAudioRenderer(
                    eventHandler = eventHandler,
                    eventListener = combinedListener,
                    audioSink = audioSink,
                    passthroughModeProvider = passthroughModeProvider,
                    audioDelayMsProvider = { audioDelayMs },
                ),
            )
            super.buildAudioRenderers(
                context,
                EXTENSION_RENDERER_MODE_OFF,
                mediaCodecSelector,
                true,
                audioSink,
                eventHandler,
                combinedListener,
                out,
            )
        }

        override fun buildTextRenderers(
            context: Context,
            output: TextOutput,
            outputLooper: Looper,
            extensionRendererMode: Int,
            out: ArrayList<Renderer>,
        ) {
            // 优先使用自定义 UvuSubtitleRenderer 接管 ASS / PGS / VobSub / SRT / VTT，
            // 尾部保留默认 TextRenderer 处理 CEA-608/708 等冷门闭路字幕
            out.add(UvuSubtitleRenderer(subtitleEngine))
            super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
        }
    }

    // ==================== Source, Probe & MKV Font Loading ====================

    private fun getOrCreateByteSession(factory: PlaybackByteSessionFactory, gen: Long): PlaybackByteSession? {
        synchronized(byteSessionLock) {
            if (gen != loadGeneration.get() || released) return null
            val existing = activeByteSession
            if (existing != null && activeByteSessionGen == gen && !existing.isClosedOrAborted) {
                return existing
            }
            return factory.openSession().also {
                activeByteSession = it
                activeByteSessionGen = gen
            }
        }
    }

    private fun buildDataSourceFactory(source: PlaybackMediaSource, gen: Long): DataSource.Factory? {
        val sessionFactory = source.byteSessionFactory
        if (sessionFactory != null) {
            val session = getOrCreateByteSession(sessionFactory, gen) ?: return null
            val prefetchBytes = if (isConstrained) {
                PrefetchingMediaByteSource.CONSTRAINED_WINDOW_BYTES
            } else {
                PrefetchingMediaByteSource.DEFAULT_WINDOW_BYTES
            }
            return ByteSourceDataSource.Factory(
                session = session,
                prefetchWindowBytes = prefetchBytes,
            )
        }
        if (source.url.startsWith("http://", ignoreCase = true) ||
            source.url.startsWith("https://", ignoreCase = true)
        ) {
            // 绝不对 OkHttpDataSource 叠双层预读，直接由 Media3 OkHttpDataSource 读取
            return PlaybackOkHttpFactory.createDataSourceFactory(
                initialUrl = source.url,
                headers = source.headers,
                redirectPolicy = source.redirectPolicy,
                allowInsecureTls = source.allowInsecureTls,
                onCrossOriginRedirect = { observedCrossOriginRedirect.set(true) },
            )
        }
        return DefaultDataSource.Factory(context)
    }

    private fun resolveMediaUri(source: PlaybackMediaSource): Uri {
        if (source.byteSessionFactory != null) {
            return Uri.parse("uvu-bytesource://uvu/${Uri.encode(source.displayName.ifBlank { "media" })}")
        }
        val raw = source.contentUri?.takeIf { it.isNotBlank() } ?: source.url
        return if (raw.startsWith("/")) Uri.fromFile(File(raw)) else Uri.parse(raw)
    }

    private fun openAuxByteSourceForProbe(source: PlaybackMediaSource, gen: Long): MediaByteSource? {
        val sessionFactory = source.byteSessionFactory
        if (sessionFactory != null) {
            val session = getOrCreateByteSession(sessionFactory, gen) ?: return null
            val prefetch = if (isConstrained) 256 * 1024 else 512 * 1024
            return PrefetchingMediaByteSource(session.openMainByteSource(), prefetch)
        }
        if (source.url.startsWith("http://", ignoreCase = true) ||
            source.url.startsWith("https://", ignoreCase = true)
        ) {
            return HttpRangeByteSource(
                url = source.url,
                headers = source.headers,
                client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = source.url,
                    redirectPolicy = source.redirectPolicy,
                    allowInsecureTls = source.allowInsecureTls,
                    headers = source.headers,
                ),
                knownLength = source.fileSizeBytes ?: -1L,
            )
        }
        val contentUri = source.contentUri?.takeIf { it.startsWith("content://", ignoreCase = true) }
        if (contentUri != null) {
            return runCatching {
                val pfd = context.contentResolver.openFileDescriptor(Uri.parse(contentUri), "r") ?: return@runCatching null
                val len = source.fileSizeBytes?.takeIf { it > 0L } ?: pfd.statSize
                SafParcelFdByteSource(pfd, len)
            }.getOrNull()
        }
        val path = when {
            source.url.startsWith("file://", ignoreCase = true) -> Uri.parse(source.url).path
            source.url.startsWith("/") -> source.url
            else -> null
        }
        val file = path?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
        return LocalFileByteSource(file)
    }

    private fun probeSourceAndStartFontLoader(source: PlaybackMediaSource, gen: Long): ContainerProbeResult? {
        if (PlaybackEngineRouter.isAdaptiveStreamingMedia(source.url, source.displayName)) {
            return null
        }
        val byteSource = openAuxByteSourceForProbe(source, gen) ?: return null
        val result = try {
            MediaContainerProbe.probe(byteSource, source.displayName)
        } finally {
            runCatching { byteSource.close() }
        }

        val attOff = result.attachmentsOffset
        val attSize = result.attachmentsSize
        if (attOff != null && attSize != null && attSize > 0L) {
            launchAsyncMkvFontExtraction(source, attOff, attSize, gen)
        }
        return result
    }

    private fun launchAsyncMkvFontExtraction(
        source: PlaybackMediaSource,
        attachmentsOffset: Long,
        attachmentsSize: Long,
        gen: Long,
    ) {
        fontExtractionJob?.cancel()
        fontExtractionJob = scope.launch(Dispatchers.IO) {
            val fontSource = openAuxByteSourceForProbe(source, gen) ?: return@launch
            try {
                // cacheDir = null：纯内存 ass_add_font/ass_clear_fonts 隔离，严禁将每集子集字体写入全局磁盘缓存
                val count = MkvFontLoader.extractFonts(
                    source = fontSource,
                    attachmentsOffset = attachmentsOffset,
                    attachmentsSize = attachmentsSize,
                    isConstrainedMemory = isConstrained,
                    cacheDir = null,
                    isCancelled = { gen != loadGeneration.get() || released || !isActive },
                    onFontReady = { name, data ->
                        if (gen == loadGeneration.get() && !released) {
                            subtitleEngine.addEmbeddedFont(name, data)
                        }
                    },
                )
                if (count > 0 && gen == loadGeneration.get() && !released) {
                    subtitleEngine.reloadFonts()
                    appLogger?.appEvent("Media3", "Extracted $count embedded MKV font(s)", LogLevel.INFO)
                }
            } catch (t: Throwable) {
                appLogger?.appEvent("Media3", "MKV font extraction skipped: ${t.message}", LogLevel.WARN)
            } finally {
                // 仅关闭次级字体读取句柄，绝不波及主播放 SMB Socket
                runCatching { fontSource.close() }
            }
        }
    }

    // ==================== Track Mapping, Safety Net & Helpers ====================

    private fun detectRuntimeIncompatibleTrack(tracks: Tracks): Pair<String, MpvLaunchProfile>? {
        val hdrCaps = platformInfo.hdrCapabilities
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val mime = fmt.sampleMimeType.orEmpty().lowercase()
                val codecs = fmt.codecs.orEmpty().lowercase()

                // DV Profile 5 on non-DV device -> slim MPV Profile B (libplacebo MMR)
                if (mime == MimeTypes.VIDEO_DOLBY_VISION || codecs.startsWith("dvhe.") || codecs.startsWith("dvh1.")) {
                    val prof = inferDvProfileFromFormat(fmt)
                    if (prof == 5 && !hdrCaps.canDecodeDv5Hardware) {
                        return "DV Profile 5 on non-Dolby Vision device; switching to libplacebo tone mapping" to MpvLaunchProfile.DV5_TONEMAP
                    }
                }
                // H.264 Hi10P (110=0x6E) / Hi422P (122=0x7A) / Hi444P (244=0xF4)
                if (mime == MimeTypes.VIDEO_H264 &&
                    (codecs.startsWith("avc1.6e") || codecs.startsWith("avc3.6e") ||
                        codecs.startsWith("avc1.7a") || codecs.startsWith("avc3.7a") ||
                        codecs.startsWith("avc1.f4") || codecs.startsWith("avc3.f4"))
                ) {
                    return "Detected H.264 10-bit / 4:2:2 / 4:4:4; switching to compatibility software decoder" to MpvLaunchProfile.COMPAT_SW
                }
            }
        }
        return null
    }

    private fun rebuildTracksSnapshot(tracks: Tracks) {
        videoTrackRefs.clear()
        audioTrackRefs.clear()
        subtitleTrackRefs.clear()

        val videos = mutableListOf<TrackInfo>()
        val audios = mutableListOf<TrackInfo>()
        val embeddedSubs = mutableListOf<TrackInfo>()

        var vidId = 1
        var audId = 1
        var subId = 1

        val externalAudioLabels = activeExternalAudioLabels
        val totalAudioGroups = tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO }
        val extAudioStartGroupOrdinal = (totalAudioGroups - externalAudioLabels.size).coerceAtLeast(0)
        var audioGroupOrdinal = 0
        var firstExternalAudioId: Int? = null
        var firstExternalAudioSelected = false

        tracks.groups.forEachIndexed { gIdx, group ->
            val isExternalAudioGroup = group.type == C.TRACK_TYPE_AUDIO &&
                externalAudioLabels.isNotEmpty() &&
                audioGroupOrdinal >= extAudioStartGroupOrdinal
            val externalAudioLabel = if (isExternalAudioGroup) {
                externalAudioLabels.getOrNull(audioGroupOrdinal - extAudioStartGroupOrdinal)
            } else {
                null
            }
            if (group.type == C.TRACK_TYPE_AUDIO) {
                audioGroupOrdinal += 1
            }
            for (tIdx in 0 until group.length) {
                val fmt = group.getTrackFormat(tIdx)
                val selected = group.isTrackSelected(tIdx)
                val codec = normalizeCodecLabel(fmt.sampleMimeType, fmt.codecs)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        val id = vidId++
                        videoTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val label = fmt.label ?: buildString {
                            if (fmt.width > 0 && fmt.height > 0) append("${fmt.width}x${fmt.height} ")
                            if (codec != null) append(codec)
                        }.trim().ifBlank { null }
                        videos += TrackInfo(id, TrackType.VIDEO, label, fmt.language, codec, false, selected)
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        val id = audId++
                        audioTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val audioTitle = fmt.label?.takeIf { it.isNotBlank() } ?: externalAudioLabel
                        if (isExternalAudioGroup && firstExternalAudioId == null) {
                            firstExternalAudioId = id
                            firstExternalAudioSelected = selected
                        }
                        audios += TrackInfo(id, TrackType.AUDIO, audioTitle, fmt.language, codec, isExternalAudioGroup, selected)
                    }
                    C.TRACK_TYPE_TEXT -> {
                        val id = subId++
                        subtitleTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val extActive = subtitleEngine.activeExternalTrackId != null
                        embeddedSubs += TrackInfo(
                            id = id,
                            type = TrackType.SUBTITLE,
                            title = fmt.label,
                            lang = fmt.language,
                            codec = codec,
                            external = false,
                            selected = selected && !extActive,
                        )
                    }
                }
            }
        }

        val allSubs = embeddedSubs + subtitleEngine.externalTrackInfos()
        _tracks.value = TrackList(video = videos, audio = audios, subtitle = allSubs)

        // 首条调用方外挂音轨每代次自动选中一次，与 MPV `audio-add ... select` 行为保持一致，用户后续可自由切换回内封音轨
        val curGen = loadGeneration.get()
        val extAudioId = firstExternalAudioId
        if (extAudioId != null && externalAudioAutoSelectedGen != curGen) {
            externalAudioAutoSelectedGen = curGen
            if (!firstExternalAudioSelected) {
                setAudioTrack(extAudioId)
            }
        }
    }

    private fun refreshTracksExternalSelection() {
        val current = _tracks.value
        val embedded = current.subtitle.filterNot { it.external }
        val extActiveId = subtitleEngine.activeExternalTrackId
        val updatedEmbedded = if (extActiveId != null) {
            embedded.map { it.copy(selected = false) }
        } else {
            embedded
        }
        val mergedSubs = updatedEmbedded + subtitleEngine.externalTrackInfos()
        _tracks.value = current.copy(subtitle = mergedSubs)
    }

    private fun startPositionHeartbeatLocked() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            var lastHealthAtMs = SystemClock.elapsedRealtime()
            while (isActive && !released) {
                val p = player
                if (p != null) {
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    if (pos != _position.value) {
                        _position.value = pos
                    }
                    if (PlaybackDiagLog.isEnabled() && p.isPlaying) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastHealthAtMs >= 10_000L) {
                            lastHealthAtMs = now
                            val bufMs = (p.bufferedPosition - pos).coerceAtLeast(0L)
                            PlaybackDiagLog.health(
                                engine = PlaybackEngineKind.MEDIA3,
                                posMs = pos,
                                dropped = droppedFramesTotal,
                                bufMs = bufMs,
                            )
                        }
                    }
                }
                delay(40L)
            }
        }
    }

    private fun emitDecoderDiagIfChanged() {
        if (!PlaybackDiagLog.isEnabled() || !hasRenderedFirstFrame) return
        val hdr = buildHdrInfo()
        val hdrLabel = when {
            hdr?.dolbyVisionProfile != null -> "dv${hdr.dolbyVisionProfile}"
            hdr?.gamma == "pq" -> "hdr10"
            hdr?.gamma == "hlg" -> "hlg"
            else -> "sdr"
        }
        val audioMode = when {
            currentAudioPassthrough -> "passthrough"
            currentAudioDecoderName?.contains("ffmpeg", ignoreCase = true) == true -> "ffmpeg_sw"
            else -> "pcm_hw"
        }
        val key = "$currentVideoDecoderName|$currentVideoIsHw|$audioMode|$currentAudioCodecName|$currentVideoW|$currentVideoH|$hdrLabel"
        if (key == lastDiagDecoderKey) return
        lastDiagDecoderKey = key
        PlaybackDiagLog.decoder(
            engine = PlaybackEngineKind.MEDIA3,
            videoCodec = currentVideoCodec,
            videoDecoder = currentVideoDecoderName,
            isHw = currentVideoIsHw,
            audioMode = audioMode,
            audioCodec = currentAudioCodecName,
            width = currentVideoW,
            height = currentVideoH,
            fps = currentVideoFps,
            hdr = hdrLabel,
        )
    }

    private fun resolveFrameRateStrategy(): Int = when (tvRefreshRateModeProvider()) {
        TvRefreshRateMode.OFF -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        TvRefreshRateMode.SEAMLESS_ONLY -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        TvRefreshRateMode.ALWAYS -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS // Media3 Surface API uses SEAMLESS; full mode handled via Display.Mode if requested
    }

    private fun applySubtitleConfigFromPlayerConfig(config: PlayerConfig) {
        subtitleEngine.applyStyle(
            SubtitleStyleConfig(
                font = config.subtitleFont,
                fontDir = config.subtitleFontDir,
                scale = config.subtitleScale,
                color = config.subtitleColor,
                borderSize = config.subtitleBorderSize,
                bold = config.subtitleBold,
                styleOverride = config.subtitleStyleOverride,
                hdrBrightness = hdrOverlayBrightnessProvider(),
                position = config.subtitlePosition,
                backgroundBox = config.subtitleBackgroundBox,
                secondaryPosition = config.secondarySubtitlePosition,
                secondaryScale = config.secondarySubtitleScale,
            ),
        )
    }

    private fun updateHdrOverlayDimmer(overrideBrightness: Float? = null) {
        val hdr = buildHdrInfo()
        val target = if (hdr?.isHDR == true) {
            (overrideBrightness ?: hdrOverlayBrightnessProvider()).coerceIn(0.4f, 1.0f)
        } else {
            1.0f
        }
        subtitleEngine.setHdrDimmer(target)
    }

    private fun buildHdrInfo(): HdrInfo? {
        val ci = currentColorInfo
        val dvProf = currentDvProfile
        val transfer = ci?.colorTransfer ?: Format.NO_VALUE
        val isPq = transfer == C.COLOR_TRANSFER_ST2084
        val isHlg = transfer == C.COLOR_TRANSFER_HLG
        val isHdr = isPq || isHlg || dvProf != null
        if (!isHdr) return null
        val gamma = when {
            isPq -> "pq"
            isHlg -> "hlg"
            else -> null
        }
        val primaries = when (ci?.colorSpace) {
            C.COLOR_SPACE_BT2020 -> "bt.2020"
            C.COLOR_SPACE_BT709 -> "bt.709"
            else -> null
        }
        return HdrInfo(
            isHDR = true,
            gamma = gamma,
            primaries = primaries,
            colormatrix = if (dvProf != null) "dolbyvision" else null,
            dolbyVisionProfile = dvProf,
        )
    }

    private fun publishMediaInfoSnapshot() {
        val src = currentSource
        val p = player
        val dur = p?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: _state.value.durationMs
        _mediaInfo.value = MediaInfo(
            title = src?.displayName,
            filePath = src?.url,
            containerFormat = src?.displayName?.substringAfterLast('.', "")?.lowercase()?.ifBlank { null },
            videoCodec = currentVideoCodec,
            audioCodec = currentAudioCodecName,
            width = currentVideoW,
            height = currentVideoH,
            fps = currentVideoFps,
            videoBitrate = currentVideoBitrate,
            audioBitrate = currentAudioBitrate,
            audioSampleRate = currentAudioSampleRate,
            audioChannels = currentAudioChannels,
            durationMs = dur,
            hdrInfo = buildHdrInfo(),
            hwdecCurrent = if (currentVideoIsHw) "mediacodec-hwc" else "sw",
            requestedHwdec = "mediacodec-hwc",
            vo = "SurfaceView",
            gpuApi = "hwc",
            rotation = currentRotation,
            pixelWidthHeightRatio = currentSar,
            engineKind = PlaybackEngineKind.MEDIA3,
            decoderName = currentVideoDecoderName,
            isHardwareDecoded = currentVideoIsHw,
            audioPassthroughActive = currentAudioPassthrough,
        )
        emitDecoderDiagIfChanged()
    }

    private fun applyEffectiveVolume() {
        val boostGain = if (!isMuted && volumePercent > 100) {
            (volumePercent / 100f).coerceIn(1f, 2f)
        } else {
            1f
        }
        volumeBoostAudioProcessor.setGainLinear(boostGain)
        val vol = if (isMuted) 0f else (volumePercent / 100f).coerceIn(0f, 1f)
        runOnMain {
            player?.volume = vol
            _state.update { it.copy(volume = volumePercent, muted = isMuted) }
        }
    }

    private fun inferDvProfileFromFormat(format: Format): Int? {
        val codecs = format.codecs.orEmpty().lowercase()
        val match = Regex("""(?:dvhe|dvh1|dvav|dav1)\.0?(\d+)""").find(codecs) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun normalizeCodecLabel(mime: String?, codecs: String?): String? {
        val m = mime?.lowercase() ?: return codecs
        return when (m) {
            MimeTypes.VIDEO_H265 -> "hevc"
            MimeTypes.VIDEO_H264 -> "h264"
            MimeTypes.VIDEO_DOLBY_VISION -> "dolbyvision"
            MimeTypes.VIDEO_AV1 -> "av1"
            MimeTypes.VIDEO_VP9 -> "vp9"
            MimeTypes.AUDIO_AC3 -> "ac3"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
            MimeTypes.AUDIO_TRUEHD -> "truehd"
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "dts"
            MimeTypes.AUDIO_FLAC -> "flac"
            MimeTypes.AUDIO_OPUS -> "opus"
            MimeTypes.AUDIO_VORBIS -> "vorbis"
            MimeTypes.AUDIO_ALAC -> "alac"
            MimeTypes.AUDIO_AAC -> "aac"
            MimeTypes.AUDIO_MPEG -> "mp3"
            MimeTypes.TEXT_SSA, "text/x-ass" -> "ass"
            MimeTypes.APPLICATION_PGS -> "pgs"
            MimeTypes.APPLICATION_VOBSUB -> "vobsub"
            MimeTypes.APPLICATION_SUBRIP -> "srt"
            MimeTypes.TEXT_VTT -> "vtt"
            else -> m.substringAfter('/')
        }
    }

    private fun buildUserErrorMessage(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        -> context.localizedStringOrFallback(
            R.string.player_err_media3_network,
            "Network connection timed out or interrupted",
        )
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> context.localizedStringOrFallback(
            R.string.player_err_media3_http_status,
            "Media server denied access or file not found",
        )
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        -> context.localizedStringOrFallback(
            R.string.player_err_media3_container,
            "Unsupported container format or corrupted file header",
        )
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> context.localizedStringOrFallback(
            R.string.player_err_media3_decoder,
            "Hardware decoder initialization failed",
        )
        else -> error.localizedMessage?.takeIf { it.isNotBlank() }
            ?: context.localizedStringOrFallback(
                R.string.player_err_media3_generic,
                "Playback error (${error.errorCodeName})",
                error.errorCodeName,
            )
    }

    private fun completeLoadTerminal(status: PlaybackStatus) {
        loadTerminalDeferred?.let { d ->
            if (!d.isCompleted) d.complete(status)
        }
    }

    private fun detachActiveByteSessionLocked(): PlaybackByteSession? = synchronized(byteSessionLock) {
        val old = activeByteSession
        activeByteSession = null
        activeByteSessionGen = -1L
        old
    }

    companion object {
        private val EXPIRED_SIGNED_LINK_STATUS_CODES = setOf(401, 403, 410)
        private const val MAX_WEBDAV_REFRESH_ATTEMPTS = 2
        private const val WEBDAV_REFRESH_WINDOW_MS = 60_000L

        internal fun resolveDv7TransformMode(
            hdrCaps: DisplayHdrCapabilities,
            doviAvailable: Boolean,
        ): Dv7TransformMode = when {
            hdrCaps.canDecodeDv7Hardware -> Dv7TransformMode.NONE
            hdrCaps.canDecodeDv81Hardware && doviAvailable -> Dv7TransformMode.CONVERT_TO_DV81
            else -> Dv7TransformMode.STRIP_TO_HDR10
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class CompositeVideoListener(
        private val a: VideoRendererEventListener,
        private val b: VideoRendererEventListener,
    ) : VideoRendererEventListener {
        override fun onVideoEnabled(counters: DecoderCounters) { a.onVideoEnabled(counters); b.onVideoEnabled(counters) }
        override fun onVideoDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            a.onVideoDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
            b.onVideoDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
        }
        override fun onVideoInputFormatChanged(format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            a.onVideoInputFormatChanged(format, decoderReuseEvaluation)
            b.onVideoInputFormatChanged(format, decoderReuseEvaluation)
        }
        override fun onDroppedFrames(count: Int, elapsedMs: Long) { a.onDroppedFrames(count, elapsedMs); b.onDroppedFrames(count, elapsedMs) }
        override fun onVideoFrameProcessingOffset(totalProcessingOffsetUs: Long, frameCount: Int) {
            a.onVideoFrameProcessingOffset(totalProcessingOffsetUs, frameCount)
            b.onVideoFrameProcessingOffset(totalProcessingOffsetUs, frameCount)
        }
        override fun onVideoSizeChanged(videoSize: VideoSize) { a.onVideoSizeChanged(videoSize); b.onVideoSizeChanged(videoSize) }
        override fun onRenderedFirstFrame(output: Any, renderTimeMs: Long) { a.onRenderedFirstFrame(output, renderTimeMs); b.onRenderedFirstFrame(output, renderTimeMs) }
        override fun onVideoDecoderReleased(decoderName: String) { a.onVideoDecoderReleased(decoderName); b.onVideoDecoderReleased(decoderName) }
        override fun onVideoDisabled(counters: DecoderCounters) { a.onVideoDisabled(counters); b.onVideoDisabled(counters) }
        override fun onVideoCodecError(videoCodecError: Exception) { a.onVideoCodecError(videoCodecError); b.onVideoCodecError(videoCodecError) }
    }

    private class CompositeAudioListener(
        private val a: AudioRendererEventListener,
        private val b: AudioRendererEventListener,
    ) : AudioRendererEventListener {
        override fun onAudioEnabled(counters: DecoderCounters) { a.onAudioEnabled(counters); b.onAudioEnabled(counters) }
        override fun onAudioDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            a.onAudioDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
            b.onAudioDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
        }
        override fun onAudioInputFormatChanged(format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            a.onAudioInputFormatChanged(format, decoderReuseEvaluation)
            b.onAudioInputFormatChanged(format, decoderReuseEvaluation)
        }
        override fun onAudioPositionAdvancing(playoutStartSystemTimeMs: Long) { a.onAudioPositionAdvancing(playoutStartSystemTimeMs); b.onAudioPositionAdvancing(playoutStartSystemTimeMs) }
        override fun onAudioUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) { a.onAudioUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs); b.onAudioUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs) }
        override fun onAudioDecoderReleased(decoderName: String) { a.onAudioDecoderReleased(decoderName); b.onAudioDecoderReleased(decoderName) }
        override fun onAudioDisabled(counters: DecoderCounters) { a.onAudioDisabled(counters); b.onAudioDisabled(counters) }
        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) { a.onSkipSilenceEnabledChanged(skipSilenceEnabled); b.onSkipSilenceEnabledChanged(skipSilenceEnabled) }
        override fun onAudioCodecError(audioCodecError: Exception) { a.onAudioCodecError(audioCodecError); b.onAudioCodecError(audioCodecError) }
        override fun onAudioSinkError(audioSinkError: Exception) { a.onAudioSinkError(audioSinkError); b.onAudioSinkError(audioSinkError) }
        override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) { a.onAudioTrackInitialized(audioTrackConfig); b.onAudioTrackInitialized(audioTrackConfig) }
        override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) { a.onAudioTrackReleased(audioTrackConfig); b.onAudioTrackReleased(audioTrackConfig) }
    }
}

/**
 * 面向 WebDAV 302 签名直链续链与 SMB 瞬时断网自愈的 Media3 [LoadErrorHandlingPolicy]：
 * - 同源认证失败（首帧前未发生跨源 302 的 401/403）或 404 快速失败，不让用户傻等 6 秒；
 * - 跨源 302 CDN 直链过期（401/403/410）允许最多 2 次快速回源重试（300ms / 1000ms），触发 OkHttp 重访规范 WebDAV URL 获取新直链；
 * - SMB / 网络瞬时 IO 断开采用有界指数退避（500ms / 1000ms / 2000ms / 3000ms），但对文件不存在/无权限等语义错误立即失败。
 */
@UnstableApi
internal class UvuLoadErrorHandlingPolicy(
    private val sourceKind: MediaSourceKind,
    private val isRedirectedOrStarted: () -> Boolean,
) : DefaultLoadErrorHandlingPolicy() {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        resolveRetryDelayMs(
            exception = loadErrorInfo.exception,
            errorCount = loadErrorInfo.errorCount,
        )

    internal fun resolveRetryDelayMs(
        exception: Throwable,
        errorCount: Int,
        httpResponseCode: Int? = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode,
    ): Long {
        if (exception is ParserException ||
            exception is FileDataSource.FileDataSourceException ||
            exception is HttpDataSource.CleartextNotPermittedException
        ) {
            return C.TIME_UNSET
        }

        if (httpResponseCode != null) {
            return when (httpResponseCode) {
                401, 403, 410 -> {
                    if (sourceKind == MediaSourceKind.WEBDAV && isRedirectedOrStarted() && errorCount <= 2) {
                        if (errorCount == 1) 300L else 1_000L
                    } else {
                        C.TIME_UNSET
                    }
                }
                429, in 500..599 -> {
                    if (errorCount <= 3) HTTP_TRANSIENT_BACKOFF_MS[errorCount - 1] else C.TIME_UNSET
                }
                else -> C.TIME_UNSET
            }
        }

        if (sourceKind == MediaSourceKind.SMB) {
            if (!SmbPlaybackSession.isConnectionResettableError(exception)) {
                return C.TIME_UNSET
            }
            return if (errorCount <= SMB_RETRY_BACKOFF_MS.size) SMB_RETRY_BACKOFF_MS[errorCount - 1] else C.TIME_UNSET
        }

        return if (errorCount <= HTTP_TRANSIENT_BACKOFF_MS.size) {
            HTTP_TRANSIENT_BACKOFF_MS[errorCount - 1]
        } else {
            C.TIME_UNSET
        }
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (sourceKind == MediaSourceKind.SMB) SMB_RETRY_BACKOFF_MS.size else HTTP_TRANSIENT_BACKOFF_MS.size

    private companion object {
        val HTTP_TRANSIENT_BACKOFF_MS = longArrayOf(500L, 1_500L, 3_000L)
        val SMB_RETRY_BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L, 3_000L)
    }
}
