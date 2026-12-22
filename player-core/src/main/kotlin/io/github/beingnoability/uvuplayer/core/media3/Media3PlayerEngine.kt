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
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.HdrInfo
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
import io.github.beingnoability.uvuplayer.smb.SmbDataSource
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

    val subtitleEngine: SubtitleEngine = SubtitleEngine(
        context = context.applicationContext,
        isConstrainedMemory = platformInfo.isConstrainedMemoryDevice,
        appLogger = appLogger,
    )

    private val delayAudioProcessor = DelayAudioProcessor()
    private val isConstrained = platformInfo.isConstrainedMemoryDevice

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
    private val smbSessionLock = Any()
    @Volatile private var activeSmbSession: SmbPlaybackSession? = null
    private var activeSmbSessionGen: Long = -1L
    @Volatile private var builtPassthroughMode: AudioPassthroughMode? = null
    private val subSwitchSeq = AtomicLong(0L)
    @Volatile private var currentConfig: PlayerConfig = PlayerConfig()
    @Volatile private var audioDelayMs: Long = 0L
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
        val oldSmb = detachActiveSmbSessionLocked()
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
        fontExtractionJob?.cancel()
        fontExtractionJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        completeLoadTerminal(PlaybackStatus.IDLE)
        val oldSmb = detachActiveSmbSessionLocked()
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
        val oldSmb = detachActiveSmbSessionLocked()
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

            // 若用户切换了 HDMI 音频直通模式，重建 ExoPlayer 使 DefaultAudioSink 立即生效
            val currentPtMode = passthroughModeProvider()
            if (player != null && builtPassthroughMode != currentPtMode) {
                releaseExoPlayerOnlyOnMain()
            }

            val exo = player ?: buildExoPlayerLocked()
            val dataSourceFactory = buildDataSourceFactory(source, gen) ?: return@launch
            val extractorsFactory = UvUExtractorsFactory(dv7TransformMode = dv7Mode)
            @Suppress("DEPRECATION")
            val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .experimentalParseSubtitlesDuringExtraction(false)

            val uri = resolveMediaUri(source)
            val mediaItem = MediaItem.Builder().setUri(uri).build()
            val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)

            exo.setVideoChangeFrameRateStrategy(resolveFrameRateStrategy())
            exo.playWhenReady = false
            exo.setMediaSource(mediaSource)
            exo.prepare()
            attachedSurface?.let { s ->
                if (s.isValid) exo.setVideoSurface(s)
            }
        }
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
        volumePercent = volume.coerceIn(0, 100)
        applyEffectiveVolume()
    }

    override fun setMuted(muted: Boolean) {
        isMuted = muted
        applyEffectiveVolume()
    }

    override fun setRate(rate: Float) {
        val clamped = rate.coerceIn(0.25f, 8.0f)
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
                        _userMessages.tryEmit("外挂字幕切换失败")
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

    override fun addExternalSubtitle(source: ExternalSubtitleSource) {
        val loadGen = loadGeneration.get()
        val switchSeq = subSwitchSeq.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@launch
            val newId = subtitleEngine.addExternalSubtitle(source, selectImmediately = true)
            if (loadGen != loadGeneration.get() || switchSeq != subSwitchSeq.get() || released) return@launch
            if (newId == null) {
                _userMessages.tryEmit("字幕加载失败：${source.displayName}")
                appLogger?.appEvent("Media3", "External subtitle failed to open (${source.displayName})", LogLevel.WARN)
                return@launch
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
            _userMessages.tryEmit("已加载字幕：${source.displayName}")
            appLogger?.appEvent("Media3", "External subtitle loaded (id=$newId, name=${source.displayName})", LogLevel.INFO)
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
            _userMessages.tryEmit("音频偏移已生效（直通轨将在切轨后以 PCM 应用延迟）")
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
        LivePlaybackStats(
            fps = currentVideoFps.takeIf { it > 0.0 },
            droppedFrames = droppedFramesTotal,
            avSyncMs = 0.0,
            cacheSeconds = bufSec,
            cacheUsedBytes = null,
        )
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
                .setAudioProcessors(arrayOf(delayAudioProcessor))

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

    private fun getOrCreateSmbSession(smbConn: io.github.beingnoability.uvuplayer.domain.SmbConnection, gen: Long): SmbPlaybackSession? {
        synchronized(smbSessionLock) {
            if (gen != loadGeneration.get() || released) return null
            val existing = activeSmbSession
            if (existing != null && activeSmbSessionGen == gen && !existing.isClosedOrAborted()) {
                return existing
            }
            return SmbPlaybackSession(smbConn).also {
                activeSmbSession = it
                activeSmbSessionGen = gen
            }
        }
    }

    private fun buildDataSourceFactory(source: PlaybackMediaSource, gen: Long): DataSource.Factory? {
        val smbConn = source.smbConnection
        val smbRelPath = source.smbRelativePath
        if (source.sourceKind == MediaSourceKind.SMB && smbConn != null && smbRelPath != null) {
            val session = getOrCreateSmbSession(smbConn, gen) ?: return null
            val prefetchBytes = if (isConstrained) {
                PrefetchingMediaByteSource.CONSTRAINED_WINDOW_BYTES
            } else {
                PrefetchingMediaByteSource.DEFAULT_WINDOW_BYTES
            }
            return SmbDataSource.Factory(
                session = session,
                relativePath = smbRelPath,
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
            )
        }
        return DefaultDataSource.Factory(context)
    }

    private fun resolveMediaUri(source: PlaybackMediaSource): Uri {
        if (source.sourceKind == MediaSourceKind.SMB && source.smbRelativePath != null) {
            return Uri.parse("smb://uvu/${Uri.encode(source.smbRelativePath)}")
        }
        val raw = source.contentUri?.takeIf { it.isNotBlank() } ?: source.url
        return if (raw.startsWith("/")) Uri.fromFile(File(raw)) else Uri.parse(raw)
    }

    private fun openAuxByteSourceForProbe(source: PlaybackMediaSource, gen: Long): MediaByteSource? {
        val smbConn = source.smbConnection
        val smbRelPath = source.smbRelativePath
        if (source.sourceKind == MediaSourceKind.SMB && smbConn != null && smbRelPath != null) {
            val session = getOrCreateSmbSession(smbConn, gen) ?: return null
            val prefetch = if (isConstrained) 256 * 1024 else 512 * 1024
            return PrefetchingMediaByteSource(session.openByteSource(smbRelPath), prefetch)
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
                        return "非杜比视界设备播放 DV Profile 5，自动切换 libplacebo 色彩重塑" to MpvLaunchProfile.DV5_TONEMAP
                    }
                }
                // H.264 Hi10P (110=0x6E) / Hi422P (122=0x7A) / Hi444P (244=0xF4)
                if (mime == MimeTypes.VIDEO_H264 &&
                    (codecs.startsWith("avc1.6e") || codecs.startsWith("avc3.6e") ||
                        codecs.startsWith("avc1.7a") || codecs.startsWith("avc3.7a") ||
                        codecs.startsWith("avc1.f4") || codecs.startsWith("avc3.f4"))
                ) {
                    return "检测到 H.264 10-bit / 4:2:2 / 4:4:4，自动切换兼容内核软解" to MpvLaunchProfile.COMPAT_SW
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

        tracks.groups.forEachIndexed { gIdx, group ->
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
                        audios += TrackInfo(id, TrackType.AUDIO, fmt.label, fmt.language, codec, false, selected)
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
        -> "网络连接超时或中断"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "媒体服务器拒绝访问或文件不存在"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        -> "容器格式不支持或文件头损坏"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> "硬件解码初始化失败"
        else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: "播放错误 (${error.errorCodeName})"
    }

    private fun completeLoadTerminal(status: PlaybackStatus) {
        loadTerminalDeferred?.let { d ->
            if (!d.isCompleted) d.complete(status)
        }
    }

    private fun detachActiveSmbSessionLocked(): SmbPlaybackSession? = synchronized(smbSessionLock) {
        val old = activeSmbSession
        activeSmbSession = null
        activeSmbSessionGen = -1L
        old
    }

    companion object {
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
