package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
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
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoRendererEventListener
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
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.ExternalAudioSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.core.subtitle.UvuSubtitleRenderer
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.platform.LogLevel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
internal data class ConfiguredMediaSourceResult(
    val mediaSource: MediaSource,
    val externalAudioLabels: List<String>,
)

@OptIn(UnstableApi::class)
internal data class BuiltExoPlayer(
    val player: ExoPlayer,
    val trackSelector: DefaultTrackSelector,
)

@OptIn(UnstableApi::class)
internal class WebDavRedirectRecoveryTracker {
    @Volatile private var attempts: Int = 0
    @Volatile private var windowStartMs: Long = 0L

    fun reset() {
        attempts = 0
        windowStartMs = 0L
    }

    /** 检查是否满足 WebDAV 302 CDN 直链过期有界原地续链条件；通过时返回 `(httpCode, attemptIndex, maxAttempts)`。 */
    fun tryAcquireAttempt(
        sourceKind: MediaSourceKind,
        error: PlaybackException,
        observedRedirectOrStarted: Boolean,
    ): Triple<Int, Int, Int>? {
        if (sourceKind != MediaSourceKind.WEBDAV) return null
        val httpError = Media3TrackAndStatsMapper.findInvalidResponseCodeException(error) ?: return null
        if (httpError.responseCode !in EXPIRED_SIGNED_LINK_STATUS_CODES) return null
        if (!observedRedirectOrStarted) return null

        val now = SystemClock.elapsedRealtime()
        if (now - windowStartMs > WINDOW_MS) {
            windowStartMs = now
            attempts = 0
        }
        if (attempts >= MAX_ATTEMPTS) return null
        attempts += 1
        return Triple(httpError.responseCode, attempts, MAX_ATTEMPTS)
    }

    private companion object {
        val EXPIRED_SIGNED_LINK_STATUS_CODES = setOf(401, 403, 410)
        const val MAX_ATTEMPTS = 2
        const val WINDOW_MS = 60_000L
    }
}

internal enum class PassthroughSubtitleRestoreMode {
    DEFAULT,
    DISABLE_TEXT,
    REAPPLY_EMBEDDED,
}

internal data class PassthroughTrackRestorePlan(
    val generation: Long,
    val audioTrackId: Int?,
    val subtitleMode: PassthroughSubtitleRestoreMode,
    val embeddedSubTrackId: Int?,
)

@OptIn(UnstableApi::class)
internal class PassthroughFallbackTracker {
    private val downgraded = AtomicBoolean(false)
    @Volatile private var pendingRestore: PassthroughTrackRestorePlan? = null

    fun reset() {
        downgraded.set(false)
        pendingRestore = null
    }

    fun isDowngraded(): Boolean = downgraded.get()

    fun armTrackRestore(plan: PassthroughTrackRestorePlan) {
        pendingRestore = plan
    }

    fun consumeTrackRestore(currentGeneration: Long): PassthroughTrackRestorePlan? {
        val plan = pendingRestore ?: return null
        pendingRestore = null
        return plan.takeIf { it.generation == currentGeneration }
    }

    fun applyPendingRestore(
        currentGeneration: Long,
        selector: DefaultTrackSelector?,
        trackRegistry: Media3TrackSelectionRegistry,
        subtitleEngine: SubtitleEngine,
    ) {
        val plan = consumeTrackRestore(currentGeneration) ?: return
        val activeSelector = selector ?: return
        plan.audioTrackId?.let { audioId ->
            if (trackRegistry.isAudioTrackSupported(audioId)) {
                trackRegistry.selectAudioTrack(activeSelector, audioId)
            }
        }
        when (plan.subtitleMode) {
            PassthroughSubtitleRestoreMode.DISABLE_TEXT -> trackRegistry.disableTextTracks(activeSelector)
            PassthroughSubtitleRestoreMode.REAPPLY_EMBEDDED -> plan.embeddedSubTrackId?.let { subId ->
                subtitleEngine.selectEmbeddedOrOff(enabled = true)
                trackRegistry.selectEmbeddedSubtitleTrack(activeSelector, subId)
            }
            PassthroughSubtitleRestoreMode.DEFAULT -> Unit
        }
    }

    /**
     * 精准判定是否允许将本次 load 的 HDMI 音频直通单次原地降级为内置 FFmpeg PCM 解码。
     * 通过全部防风暴/防死循环守卫后返回命中的 FFmpeg 解码器名（如 `"truehd"` / `"eac3"` / `"dca"`）。
     */
    fun tryAcquireFallback(
        error: PlaybackException,
        effectiveMode: AudioPassthroughMode,
        audioDelayMs: Long,
        supportsFfmpegCodec: (String) -> Boolean = UvuFfmpegAudioBridge::supportsCodec,
    ): String? {
        if (effectiveMode == AudioPassthroughMode.OFF || audioDelayMs != 0L) return null
        if (error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED) return null
        val failedFormat = findAudioSinkInitOrConfigFormat(error) ?: return null
        val mime = failedFormat.sampleMimeType ?: return null
        if (!UvuFfmpegAudioRenderer.isPassthroughCandidateMime(mime)) return null
        val ffmpegCodec = UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(mime, failedFormat.pcmEncoding)
            ?: return null
        if (!supportsFfmpegCodec(ffmpegCodec)) return null
        if (!downgraded.compareAndSet(false, true)) return null
        return ffmpegCodec
    }

    companion object {
        internal fun findAudioSinkInitOrConfigFormat(error: Throwable?): Format? {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 10) {
                when (cur) {
                    is AudioSink.InitializationException -> return cur.format
                    is AudioSink.ConfigurationException -> return cur.format
                }
                cur = cur.cause
                depth++
            }
            return null
        }

        internal fun buildTrackRestorePlan(
            generation: Long,
            awaitingTerminal: Boolean,
            userSelectedAudioTrackId: Int?,
            activeExternalSubTrackId: Int?,
            tracks: TrackList,
        ): PassthroughTrackRestorePlan {
            val audioId = userSelectedAudioTrackId ?: if (!awaitingTerminal) {
                tracks.audio.firstOrNull { it.selected }?.id
            } else {
                null
            }
            val selectedEmbeddedSubId = if (activeExternalSubTrackId == null) {
                tracks.subtitle.firstOrNull { !it.external && it.selected }?.id
            } else {
                null
            }
            val subtitleMode = when {
                activeExternalSubTrackId != null -> PassthroughSubtitleRestoreMode.DISABLE_TEXT
                !awaitingTerminal && tracks.subtitle.none { it.selected } -> PassthroughSubtitleRestoreMode.DISABLE_TEXT
                selectedEmbeddedSubId != null -> PassthroughSubtitleRestoreMode.REAPPLY_EMBEDDED
                else -> PassthroughSubtitleRestoreMode.DEFAULT
            }
            return PassthroughTrackRestorePlan(
                generation = generation,
                audioTrackId = audioId,
                subtitleMode = subtitleMode,
                embeddedSubTrackId = selectedEmbeddedSubId,
            )
        }
    }
}

/**
 * Media3 媒体源、外挂音轨合并、播前容器探测与 MKV 内嵌字体提取构造器：
 * 保持无主线程播放器状态与会话生命周期归属（所有 `activeByteSession` 与 `ExoPlayer` 生命周期仍由 [Media3PlayerEngine] 独占）。
 */
@OptIn(UnstableApi::class)
internal class Media3MediaSourceFactory(
    private val context: Context,
    private val isConstrained: Boolean,
    private val appLogger: AppLogger?,
    private val getOrCreateByteSession: (PlaybackByteSessionFactory, Long) -> PlaybackByteSession?,
    private val onCrossOriginRedirect: () -> Unit,
    private val isRedirectedOrStarted: () -> Boolean,
) {

    fun buildExoPlayer(renderersFactory: DefaultRenderersFactory): BuiltExoPlayer {
        val selector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTunnelingEnabled(false) // ASS 字幕需读取帧时间戳且兼容所有电视 HWC
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(false)
                .build()
        }
        val targetBufferBytes = if (isConstrained) 20 * 1024 * 1024 else 64 * 1024 * 1024
        val minBufMs = if (isConstrained) 15_000 else 20_000
        val maxBufMs = if (isConstrained) 30_000 else 50_000
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBufMs, maxBufMs, 1_500, 3_000)
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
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
        return BuiltExoPlayer(exo, selector)
    }

    fun resolveDv7TransformModeForPlayback(
        hdrCaps: DisplayHdrCapabilities,
        probeResult: ContainerProbeResult?,
    ): Dv7TransformMode {
        val needsDovi = !hdrCaps.canDecodeDv7Hardware && hdrCaps.canDecodeDv81Hardware
        val dv7Mode = Media3PlayerEngine.resolveDv7TransformMode(
            hdrCaps = hdrCaps,
            doviAvailable = if (needsDovi) UvuDoviBridge.isAvailable() else false,
        )
        if (probeResult?.dolbyVisionProfile == 7 && dv7Mode != Dv7TransformMode.NONE) {
            appLogger?.appEvent("Media3", "DV Profile 7 detected -> transform mode=$dv7Mode", LogLevel.INFO)
        }
        return dv7Mode
    }

    fun createConfiguredMediaSource(
        source: PlaybackMediaSource,
        gen: Long,
        dv7Mode: Dv7TransformMode,
    ): ConfiguredMediaSourceResult? {
        val dataSourceFactory = buildDataSourceFactory(source, gen) ?: return null
        val extractorsFactory = UvUExtractorsFactory(dv7TransformMode = dv7Mode)
        val errorPolicy = UvuLoadErrorHandlingPolicy(
            sourceKind = source.sourceKind,
            isRedirectedOrStarted = isRedirectedOrStarted,
        )
        @Suppress("DEPRECATION")
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(errorPolicy)
            .experimentalParseSubtitlesDuringExtraction(false)
        val uri = resolveMediaUri(source)
        val mediaItem = MediaItem.Builder().setUri(uri).build()
        val mainMediaSource = mediaSourceFactory.createMediaSource(mediaItem)

        if (source.externalAudioTracks.isEmpty()) {
            return ConfiguredMediaSourceResult(mainMediaSource, emptyList())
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
        if (mergedSources.size == 1) {
            return ConfiguredMediaSourceResult(mainMediaSource, mergedLabels)
        }
        // 严禁 clipDurations = true（多 Period / 动态窗口 HLS·DASH 上会触发 IllegalClippingException 炸毁主视频）
        return ConfiguredMediaSourceResult(
            mediaSource = MergingMediaSource(
                /* adjustPeriodTimeOffsets = */ true,
                /* clipDurations = */ false,
                *mergedSources.toTypedArray(),
            ),
            externalAudioLabels = mergedLabels,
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
                    context.contentResolver.openAssetFileDescriptor(audio.contentUri.toUri(), "r")?.use { true } == true
                }.getOrDefault(false)
            } else {
                val path = if (audio.uriOrPath.startsWith("file://", ignoreCase = true)) {
                    runCatching { audio.uriOrPath.toUri().path }.getOrNull()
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
        val audioUri = if (raw.startsWith("/")) Uri.fromFile(File(raw)) else raw.toUri()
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
                onCrossOriginRedirect = { onCrossOriginRedirect() },
            )
        }
        return DefaultDataSource.Factory(context)
    }

    private fun resolveMediaUri(source: PlaybackMediaSource): Uri {
        if (source.byteSessionFactory != null) {
            return "uvu-bytesource://uvu/${Uri.encode(source.displayName.ifBlank { "media" })}".toUri()
        }
        val raw = source.contentUri?.takeIf { it.isNotBlank() } ?: source.url
        return if (raw.startsWith("/")) Uri.fromFile(File(raw)) else raw.toUri()
    }

    fun openAuxByteSourceForProbe(source: PlaybackMediaSource, gen: Long): MediaByteSource? {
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
                val pfd = context.contentResolver.openFileDescriptor(contentUri.toUri(), "r") ?: return@runCatching null
                val len = source.fileSizeBytes?.takeIf { it > 0L } ?: pfd.statSize
                SafParcelFdByteSource(pfd, len)
            }.getOrNull()
        }
        val path = when {
            source.url.startsWith("file://", ignoreCase = true) -> source.url.toUri().path
            source.url.startsWith("/") -> source.url
            else -> null
        }
        val file = path?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
        return LocalFileByteSource(file)
    }

    fun probeSource(source: PlaybackMediaSource, gen: Long): ContainerProbeResult? {
        if (PlaybackEngineRouter.isAdaptiveStreamingMedia(source.url, source.displayName)) {
            return null
        }
        val byteSource = openAuxByteSourceForProbe(source, gen) ?: return null
        return try {
            MediaContainerProbe.probe(byteSource, source.displayName)
        } finally {
            runCatching { byteSource.close() }
        }
    }

    fun extractEmbeddedFonts(
        source: PlaybackMediaSource,
        attachmentsOffset: Long,
        attachmentsSize: Long,
        gen: Long,
        isCancelled: () -> Boolean,
        onFontReady: (String, ByteArray) -> Unit,
    ): Int {
        val fontSource = openAuxByteSourceForProbe(source, gen) ?: return 0
        return try {
            // cacheDir = null：纯内存 ass_add_font/ass_clear_fonts 隔离，严禁将每集子集字体写入全局磁盘缓存
            MkvFontLoader.extractFonts(
                source = fontSource,
                attachmentsOffset = attachmentsOffset,
                attachmentsSize = attachmentsSize,
                isConstrainedMemory = isConstrained,
                cacheDir = null,
                isCancelled = isCancelled,
                onFontReady = onFontReady,
            )
        } finally {
            // 仅关闭次级字体读取句柄，绝不波及主播放 SMB Socket
            runCatching { fontSource.close() }
        }
    }
}

@OptIn(UnstableApi::class)
internal data class Media3AudioPipelineConfig(
    val stereoDownmixAudioProcessor: StereoDownmixAudioProcessor,
    val delayAudioProcessor: DelayAudioProcessor,
    val volumeBoostAudioProcessor: VolumeBoostAudioProcessor,
    val passthroughModeProvider: () -> AudioPassthroughMode,
    val audioDelayMsProvider: () -> Long,
)

@OptIn(UnstableApi::class)
internal class UvuMedia3RenderersFactory(
    context: Context,
    private val audioPipeline: Media3AudioPipelineConfig,
    private val videoEventListener: VideoRendererEventListener,
    private val audioEventListener: AudioRendererEventListener,
    private val subtitleEngine: SubtitleEngine,
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
        setEnableDecoderFallback(true)
    }

    @Suppress("DEPRECATION")
    public override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        // Media3 1.11.2 的 DefaultAudioSink.Builder(context) 在 context != null 时会丢弃 setAudioCapabilities(...)
        // 并注册 AudioCapabilitiesReceiver 覆写回系统默认能力；因此仅 AUTO 传入 context 动态探测 HDMI，
        // OFF / FORCE 必须使用无参 DefaultAudioSink.Builder() 以确保显式 AudioCapabilities 真正生效。
        // 同时保持 enableFloatOutput=false，确保全部解码 PCM 统一经 16-bit 处理器链（下混/延迟/增益/夜间 DRC）。
        val builder = when (audioPipeline.passthroughModeProvider()) {
            AudioPassthroughMode.AUTO -> DefaultAudioSink.Builder(context)
            AudioPassthroughMode.OFF -> DefaultAudioSink.Builder()
                .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            AudioPassthroughMode.FORCE -> DefaultAudioSink.Builder()
                .setAudioCapabilities(
                    AudioCapabilities(
                        intArrayOf(
                            C.ENCODING_AC3,
                            C.ENCODING_E_AC3,
                            C.ENCODING_E_AC3_JOC,
                            C.ENCODING_DTS,
                            C.ENCODING_DTS_HD,
                            C.ENCODING_DOLBY_TRUEHD,
                        ),
                        8,
                    ),
                )
        }
        return builder
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(
                arrayOf(
                    audioPipeline.stereoDownmixAudioProcessor,
                    audioPipeline.delayAudioProcessor,
                    audioPipeline.volumeBoostAudioProcessor,
                ),
            )
            .build()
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
                passthroughModeProvider = audioPipeline.passthroughModeProvider,
                audioDelayMsProvider = audioPipeline.audioDelayMsProvider,
                stereoDownmixModeProvider = audioPipeline.stereoDownmixAudioProcessor::currentMode,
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

@OptIn(UnstableApi::class)
internal class CompositeVideoListener(
    private val a: VideoRendererEventListener,
    private val b: VideoRendererEventListener,
) : VideoRendererEventListener {
    override fun onVideoEnabled(counters: DecoderCounters) { a.onVideoEnabled(counters); b.onVideoEnabled(counters) }
    override fun onVideoDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        a.onVideoDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
        b.onVideoDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
    }
    override fun onVideoInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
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

@OptIn(UnstableApi::class)
internal class CompositeAudioListener(
    private val a: AudioRendererEventListener,
    private val b: AudioRendererEventListener,
) : AudioRendererEventListener {
    override fun onAudioEnabled(counters: DecoderCounters) { a.onAudioEnabled(counters); b.onAudioEnabled(counters) }
    override fun onAudioDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        a.onAudioDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
        b.onAudioDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
    }
    override fun onAudioInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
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
