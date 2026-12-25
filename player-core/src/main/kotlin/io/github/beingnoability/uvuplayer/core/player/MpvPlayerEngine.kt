package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import android.net.Uri
import android.view.Surface
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LoopbackRangeBridge
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuNativeLoader
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 瘦身版内置 `libmpv` 兼容播放内核（实现统一 [PlaybackEngine] SPI）：
 * - 专职承接 Media3 不适合的 ~3–5% 兼容边界（非 DV 设备 DV5 `libplacebo` 重塑、Hi10P、VC-1/RealVideo/无硬解 AV1、
 *   RMVB/WMV/ASF/FLV/有序章节 MKV、Media3 播前异常透明回退）；
 * - 通过统一 [LoopbackRangeBridge] 消费 `MediaByteSource`（SMB / WebDAV / SAF），零 `SystemCaBundle`、零 `SmbProxyFileDescriptorAccess`；
 * - 保留 `MpvPlayerEngine$MpvEventBridge` 与 `MpvPlayerEngine$MpvLogBridge` 类名与 R8 规则严格对齐。
 */
class MpvPlayerEngine internal constructor(
    private val platformInfo: PlatformInfo,
    private val logger: AppLogger? = null,
    private val androidContext: Context? = null,
    nativeFactory: NativeMpvFactory? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PlaybackEngine {

    constructor(
        context: Context,
        platformInfo: PlatformInfo,
        logger: AppLogger? = null,
    ) : this(
        platformInfo = platformInfo,
        logger = logger,
        androidContext = context.applicationContext,
        nativeFactory = null,
    )

    override val engineKind: PlaybackEngineKind = PlaybackEngineKind.MPV
    override val kernelName: String = "MPV"

    private val ioDispatcher: CoroutineDispatcher = ioDispatcher
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val loadSeq = AtomicLong(0L)
    private sealed interface ExternalSubTask {
        data class Primary(
            val seq: Long,
            val source: ExternalSubtitleSource,
            val selectImmediately: Boolean,
            val silent: Boolean,
        ) : ExternalSubTask

        data class Secondary(
            val seq: Long,
            val source: ExternalSubtitleSource,
        ) : ExternalSubTask
    }
    // 单消费者无界 FIFO 通道：调用线程同步 trySend 保证多条外挂字幕严格按提交顺序串行派发至 actor，杜绝多线程争锁乱序
    private val externalSubChannel = kotlinx.coroutines.channels.Channel<ExternalSubTask>(
        kotlinx.coroutines.channels.Channel.UNLIMITED,
    )
    private val releaseRequested = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()
    private val bridgeLock = Any()
    private val loopbackEntrySeq = java.util.concurrent.atomic.AtomicInteger(0)
    private var bridgeOwnerSeq: Long = -1L
    private var loopbackBridge: LoopbackRangeBridge? = null
    private var activeByteSession: PlaybackByteSession? = null
    private var activePlaylistFile: File? = null

    private val actor: MpvEngineActor = MpvEngineActor(
        nativeFactory = NativeMpvFactory {
            val customFactory = nativeFactory
            if (customFactory != null) {
                customFactory.create()
            } else {
                val ctx = requireNotNull(androidContext) { "Android Context not provided" }
                UvuNativeLoader.ensureMpvLoaded()
                MPVLib.create(ctx)?.let(::AndroidNativeMpv)
            }
        },
        isConstrainedMemory = { platformInfo.isConstrainedMemoryDevice },
        logger = logger,
        ioDispatcher = ioDispatcher,
        androidContext = androidContext,
    )

    override val state: StateFlow<PlayerState> = actor.state
    override val position: StateFlow<Long> = actor.position
    override val mediaInfo: StateFlow<MediaInfo?> = actor.mediaInfo
    override val tracks: StateFlow<TrackList> = actor.tracks
    override val chapters: StateFlow<List<ChapterInfo>> = actor.chapters
    override val surfaceAttached: StateFlow<Boolean> = actor.surfaceAttached
    override val userMessages: SharedFlow<String> = actor.userMessages
    override val frameClockAnchor: StateFlow<FrameClockAnchor?> = MutableStateFlow(null).asStateFlow()

    init {
        ioScope.launch {
            for (task in externalSubChannel) {
                when (task) {
                    is ExternalSubTask.Primary -> handleAddExternalSubtitleTask(task)
                    is ExternalSubTask.Secondary -> handleSetSecondarySubtitleTask(task)
                }
            }
        }
    }

    override fun needsInit(): Boolean = actor.needsInit()

    internal fun currentProfile(): MpvLaunchProfile = actor.currentProfile()

    override fun init(config: PlayerConfig) = actor.submitInit(config, MpvLaunchProfile.COMPAT_SW)

    fun init(config: PlayerConfig, profile: MpvLaunchProfile) = actor.submitInit(config, profile)

    override fun applyRuntimeConfig(config: PlayerConfig) = actor.submitApplyRuntimeConfig(config)

    override suspend fun beginSourceSwitch() {
        loadSeq.incrementAndGet()
        withContext(ioDispatcher) { abortAndCloseLoopbackAndSmb() }
        actor.beginSourceSwitch()
    }

    override fun releaseAsync(): Deferred<Unit> {
        if (!releaseRequested.compareAndSet(false, true)) {
            return releaseDone
        }
        loadSeq.incrementAndGet()
        externalSubChannel.close()
        val detached = detachLoopbackAndSessionLocked()
        runCatching { detached.second?.abortSession() }
        val actorDeferred = actor.releaseAsync()
        ioScope.launch {
            try {
                closeDetachedLoopbackAndSession(detached)
                actorDeferred.await()
            } finally {
                releaseDone.complete(Unit)
                ioScope.cancel()
            }
        }
        return releaseDone
    }

    override suspend fun releaseAndAwait() {
        releaseAsync().await()
    }

    override fun close() = runBlocking {
        releaseAndAwait()
    }

    override fun attachSurface(surface: Surface) { actor.postAction { onSurfaceAvailable(surface) } }
    internal fun attachSurfaceAny(surface: Any) { actor.postAction { onSurfaceAvailable(surface) } }
    override fun updateSurfaceSize(width: Int, height: Int) { actor.postAction { onSurfaceSizeChanged(width, height) } }
    override fun detachSurface() { actor.postAction { onSurfaceDestroyed() } }

    override fun load(source: PlaybackMediaSource) {
        if (releaseRequested.get()) return
        val seq = loadSeq.incrementAndGet()
        // 同步推进 loadReadyGate 与占位 ActiveLoad，确保 awaitCurrentLoadTerminal()/startPlaybackAt() 绝不撞上上一集残余态
        val loadId = actor.prepareAsyncLoad()
        if (loadId < 0L) return
        val detached = detachLoopbackAndSessionLocked()
        runCatching { detached.second?.abortSession() }
        // 所有 ServerSocket 绑定、.m3u 落盘与旧 SMB/Loopback 释放全部在 ioDispatcher 执行，严禁阻塞主线程
        ioScope.launch {
            closeDetachedLoopbackAndSession(detached)
            if (seq != loadSeq.get() || releaseRequested.get()) return@launch
            val resolved = runCatching { resolvePlayableUrlForMpv(source, seq) }.getOrElse { err ->
                if (seq == loadSeq.get() && !releaseRequested.get()) {
                    val reason = err.message ?: err.javaClass.simpleName
                    actor.failPreparedLoad(
                        loadId,
                        androidContext?.localizedStringOrFallback(
                            R.string.player_err_mpv_prepare_failed,
                            "Failed to prepare playback: $reason",
                            reason,
                        ) ?: "Failed to prepare playback: $reason",
                    )
                }
                return@launch
            } ?: return@launch
            if (seq != loadSeq.get() || releaseRequested.get()) {
                closeDetachedLoopbackAndSession(detachLoopbackAndSessionLocked(expectedSeq = seq))
                return@launch
            }
            val externalAudios = resolveExternalAudiosForMpv(source, seq)
            actor.dispatchPreparedLoad(
                loadId = loadId,
                url = resolved.first,
                orderedChaptersPlaylistPath = resolved.second,
                profile = source.mpvProfile,
                externalAudios = externalAudios,
            )
        }
    }

    /** 供纯 JVM 契约测试直接加载 URL。 */
    internal fun load(url: String) {
        actor.submitLoad(url)
    }

    override suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = actor.awaitCurrentLoadTerminal()
    override suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean): Boolean =
        actor.startPlaybackAt(positionMs, autoUnpause)
    override fun play() { actor.postAction { playOnActor() } }
    override fun pause() { actor.postAction { pauseOnActor() } }
    override fun seekTo(positionMs: Long, exact: Boolean) { actor.postAction { seekOnActor(positionMs, exact) } }
    override fun setVolume(volume: Int) { actor.postAction { setVolumeOnActor(volume) } }
    override fun setMuted(muted: Boolean) { actor.postAction { setMutedOnActor(muted) } }
    override fun setNightAudioDrc(enabled: Boolean) { actor.postAction { setNightAudioDrcOnActor(enabled) } }
    override fun setRate(rate: Float) { actor.postAction { setRateOnActor(rate) } }
    override fun forceError(message: String) = actor.forceError(message)

    override fun setAudioTrack(id: Int) { actor.postAction { setAudioTrackOnActor(id) } }
    override fun setSubtitleTrack(id: Int) { actor.postAction { setSubtitleTrackOnActor(id) } }
    override fun setVideoTrack(id: Int) { actor.postAction { setVideoTrackOnActor(id) } }

    override fun addExternalSubtitle(
        source: ExternalSubtitleSource,
        selectImmediately: Boolean,
        silent: Boolean,
    ) {
        if (releaseRequested.get()) return
        externalSubChannel.trySend(
            ExternalSubTask.Primary(
                seq = loadSeq.get(),
                source = source,
                selectImmediately = selectImmediately,
                silent = silent,
            ),
        )
    }

    private fun handleAddExternalSubtitleTask(task: ExternalSubTask.Primary) {
        val seq = task.seq
        val source = task.source
        if (seq != loadSeq.get() || releaseRequested.get()) return
        val target = when {
            !source.localPath.isNullOrBlank() -> source.localPath
            source.byteSourceFactory != null -> {
                val bridge = ensureLoopbackBridgeForSeq(seq)
                val ext = io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
                    .normalizeSafeExtension(source.formatExtension, requireKnownSubtitle = true)
                    ?: io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
                        .extractKnownSubtitleExtension(source.displayName)
                    ?: source.displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
                val stem = "sub_${loopbackEntrySeq.incrementAndGet()}"
                val entryId = stem + if (ext.isNotEmpty()) ".$ext" else ""
                // 若为 VobSub (.idx + 伴生 .sub)，以相同前缀注册 .sub，确保 libmpv/FFmpeg 请求伴生文件返回 200 而非 404
                if (source.companionByteSourceFactory != null) {
                    bridge?.registerEntry("$stem.sub", sourceFactory = source.companionByteSourceFactory)
                }
                bridge?.registerEntry(entryId, sourceFactory = source.byteSourceFactory)
            }
            else -> null
        }
        if (target == null) {
            if (!task.silent) {
                actor.emitUserMessage(
                    androidContext?.localizedStringOrFallback(
                        R.string.player_toast_sub_load_failed,
                        "Failed to load subtitle: ${source.displayName}",
                        source.displayName,
                    ) ?: "Failed to load subtitle: ${source.displayName}",
                )
            }
            return
        }
        if (seq != loadSeq.get() || releaseRequested.get()) return
        val knownExt = io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
            .extractKnownSubtitleExtension(source.displayName)
        val cleanTitle = if (knownExt != null) {
            source.displayName.substringBeforeLast('.').ifBlank { source.displayName }
        } else {
            source.displayName
        }
        actor.postAction { addExternalSubtitleOnActor(target, cleanTitle, select = task.selectImmediately) }
        if (!task.silent) {
            actor.emitUserMessage(
                androidContext?.localizedStringOrFallback(
                    R.string.player_msg_sub_loaded,
                    "Subtitle loaded: ${source.displayName}",
                    source.displayName,
                ) ?: "Subtitle loaded: ${source.displayName}",
            )
        }
    }

    override fun setSecondarySubtitle(source: ExternalSubtitleSource?) {
        if (source == null) {
            actor.postAction { setSecondarySubtitleOnActor(null, null) }
            return
        }
        if (releaseRequested.get()) return
        externalSubChannel.trySend(ExternalSubTask.Secondary(seq = loadSeq.get(), source = source))
    }

    private fun handleSetSecondarySubtitleTask(task: ExternalSubTask.Secondary) {
        val seq = task.seq
        val source = task.source
        if (seq != loadSeq.get() || releaseRequested.get()) return
        val target = when {
            !source.localPath.isNullOrBlank() -> source.localPath
            source.byteSourceFactory != null -> {
                val bridge = ensureLoopbackBridgeForSeq(seq)
                val ext = io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
                    .normalizeSafeExtension(source.formatExtension, requireKnownSubtitle = true)
                    ?: io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
                        .extractKnownSubtitleExtension(source.displayName)
                    ?: source.displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
                val stem = "secsub_${loopbackEntrySeq.incrementAndGet()}"
                val entryId = stem + if (ext.isNotEmpty()) ".$ext" else ".srt"
                bridge?.registerEntry(entryId, sourceFactory = source.byteSourceFactory)
            }
            else -> null
        }
        if (target == null) {
            actor.emitUserMessage(
                androidContext?.localizedStringOrFallback(
                    R.string.player_toast_sec_sub_load_failed,
                    "Failed to load secondary subtitle: ${source.displayName}",
                    source.displayName,
                ) ?: "Failed to load secondary subtitle: ${source.displayName}",
            )
            return
        }
        if (seq != loadSeq.get() || releaseRequested.get()) return
        val knownExt = io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
            .extractKnownSubtitleExtension(source.displayName)
        val cleanTitle = if (knownExt != null) {
            source.displayName.substringBeforeLast('.').ifBlank { source.displayName }
        } else {
            source.displayName
        }
        actor.postAction { setSecondarySubtitleOnActor(target, cleanTitle) }
        actor.emitUserMessage(
            androidContext?.localizedStringOrFallback(
                R.string.player_msg_sec_sub_loaded,
                "Secondary subtitle loaded: ${source.displayName}",
                source.displayName,
            ) ?: "Secondary subtitle loaded: ${source.displayName}",
        )
    }

    override fun applySubtitleStyle(style: SubtitleStyleConfig) {
        actor.postAction { applySubtitleStyleOnActor(style) }
    }

    override fun setSubtitleDelayMs(delayMs: Long) {
        actor.postAction { setSubDelayMsOnActor(delayMs) }
    }

    override fun setAudioDelayMs(delayMs: Long) {
        actor.postAction { setAudioDelayMsOnActor(delayMs) }
    }

    override fun setVideoAspectMode(mode: VideoAspectMode) {
        actor.postAction { setVideoAspectModeOnActor(mode) }
    }

    override fun setVideoZoom(zoomFactor: Float) {
        actor.postAction { setVideoZoomOnActor(zoomFactor) }
    }

    override suspend fun readLiveStats(): LivePlaybackStats = actor.readLiveStats()
    internal suspend fun readLiveStats(timeoutMs: Long): LivePlaybackStats = actor.readLiveStats(timeoutMs)

    // ==================== LoopbackRangeBridge Resolution ====================

    private fun ensureLoopbackBridgeForSeq(expectedSeq: Long): LoopbackRangeBridge? = synchronized(bridgeLock) {
        if (expectedSeq != loadSeq.get() || releaseRequested.get()) return@synchronized null
        val existing = loopbackBridge
        if (existing != null && bridgeOwnerSeq == expectedSeq) return@synchronized existing
        runCatching { LoopbackRangeBridge() }.getOrNull()?.also { created ->
            if (expectedSeq != loadSeq.get() || releaseRequested.get()) {
                runCatching { created.close() }
                return@synchronized null
            }
            loopbackBridge = created
            bridgeOwnerSeq = expectedSeq
        }
    }

    private fun resolvePlayableUrlForMpv(source: PlaybackMediaSource, seq: Long): Pair<String, String?>? {
        if (seq != loadSeq.get() || releaseRequested.get()) return null
        // 本地直接文件路径直接给 libmpv（零回环拷贝，且原生支持同目录有序章节 MKV）
        if (source.sourceKind == MediaSourceKind.LOCAL && source.contentUri.isNullOrBlank()) {
            val raw = source.url
            if (raw.startsWith("/") || raw.startsWith("file://", ignoreCase = true)) {
                return raw to null
            }
        }

        val bridge = ensureLoopbackBridgeForSeq(seq) ?: if (seq == loadSeq.get() && !releaseRequested.get()) {
            throw java.io.IOException("Playback loopback bridge unavailable")
        } else {
            return null
        }
        var createdSession: PlaybackByteSession? = null
        val factory: (() -> MediaByteSource)? = when {
            source.byteSessionFactory != null -> {
                val session = source.byteSessionFactory.openSession()
                val installed = synchronized(bridgeLock) {
                    if (seq == loadSeq.get() && !releaseRequested.get() && bridgeOwnerSeq == seq) {
                        activeByteSession = session
                        true
                    } else {
                        false
                    }
                }
                if (!installed) {
                    runCatching { session.abortSession() }
                    runCatching { session.close() }
                    return null
                }
                createdSession = session
                val prefetchBytes = if (platformInfo.isConstrainedMemoryDevice) {
                    PrefetchingMediaByteSource.CONSTRAINED_WINDOW_BYTES
                } else {
                    PrefetchingMediaByteSource.DEFAULT_WINDOW_BYTES
                }
                { PrefetchingMediaByteSource(session.openMainByteSource(), prefetchBytes) }
            }
            source.url.startsWith("http://", ignoreCase = true) ||
                source.url.startsWith("https://", ignoreCase = true) -> {
                val client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = source.url,
                    redirectPolicy = source.redirectPolicy,
                    allowInsecureTls = source.allowInsecureTls,
                    headers = source.headers,
                )
                val u = source.url
                val hdrs = source.headers
                val knownLen = source.fileSizeBytes ?: -1L
                { HttpRangeByteSource(url = u, headers = hdrs, client = client, knownLength = knownLen) }
            }
            !source.contentUri.isNullOrBlank() && androidContext != null -> {
                val ctx = androidContext
                val uri = Uri.parse(source.contentUri)
                val knownLen = source.fileSizeBytes ?: -1L
                {
                    val pfd = checkNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")) {
                        ctx.localizedStringOrFallback(R.string.player_err_mpv_open_saf, "Unable to open SAF file")
                    }
                    SafParcelFdByteSource(pfd, if (knownLen > 0L) knownLen else pfd.statSize)
                }
            }
            else -> null
        }

        if (factory == null) return source.url to null
        val mainExt = source.displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
        val mainEntryId = "main_${loopbackEntrySeq.incrementAndGet()}" + if (mainExt.isNotEmpty()) ".$mainExt" else ".mkv"
        val mainLoopbackUrl = bridge.registerEntry(mainEntryId, sourceFactory = factory)

        // 远程有序章节 / 片段链接 MKV：注册同目录 .mkv 兄弟文件并写入临时 .m3u 交给 --ordered-chapters-files
        var playlistPath: String? = null
        val opener = source.siblingByteSourceOpener
        val cacheDir = androidContext?.cacheDir
        if (opener != null && cacheDir != null && source.siblingNamesInDir.isNotEmpty()) {
            val entryIds = mutableListOf(mainEntryId)
            for (sibName in source.siblingNamesInDir) {
                if (sibName == source.displayName) continue
                if (!sibName.endsWith(".mkv", ignoreCase = true) && !sibName.endsWith(".mka", ignoreCase = true)) continue
                val sibExt = sibName.substringAfterLast('.', "mkv").lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "mkv" }
                val sibEntryId = "sib_${loopbackEntrySeq.incrementAndGet()}.$sibExt"
                bridge.registerEntry(sibEntryId) {
                    opener(sibName) ?: throw java.io.IOException(
                        androidContext.localizedStringOrFallback(
                            R.string.player_err_mpv_open_chapter_sibling,
                            "Unable to open linked chapter file: $sibName",
                            sibName,
                        ),
                    )
                }
                entryIds += sibEntryId
            }
            if (entryIds.size > 1) {
                runCatching {
                    val m3u = bridge.writeOrderedChaptersPlaylist(cacheDir, entryIds)
                    val kept = synchronized(bridgeLock) {
                        if (seq == loadSeq.get() && !releaseRequested.get() && bridgeOwnerSeq == seq) {
                            activePlaylistFile = m3u
                            true
                        } else {
                            false
                        }
                    }
                    if (kept) {
                        playlistPath = m3u.absolutePath
                    } else {
                        runCatching { m3u.delete() }
                    }
                }
            }
        }
        if (seq != loadSeq.get() || releaseRequested.get()) {
            if (createdSession != null) {
                closeDetachedLoopbackAndSession(detachLoopbackAndSessionLocked(expectedSeq = seq))
            }
            return null
        }
        return mainLoopbackUrl to playlistPath
    }

    private fun resolveExternalAudiosForMpv(
        source: PlaybackMediaSource,
        seq: Long,
    ): List<PendingExternalAudio> {
        if (source.externalAudioTracks.isEmpty() || seq != loadSeq.get() || releaseRequested.get()) {
            return emptyList()
        }
        val resolved = ArrayList<PendingExternalAudio>(source.externalAudioTracks.size)
        for (audio in source.externalAudioTracks) {
            if (seq != loadSeq.get() || releaseRequested.get()) break
            val targetUrl: String? = when {
                !audio.contentUri.isNullOrBlank() && androidContext != null -> {
                    val ctx = androidContext
                    val uri = Uri.parse(audio.contentUri)
                    val readable = runCatching {
                        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
                    }.getOrDefault(false)
                    if (!readable) {
                        null
                    } else {
                        val bridge = ensureLoopbackBridgeForSeq(seq)
                        val ext = audio.displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
                        val entryId = "aud_${loopbackEntrySeq.incrementAndGet()}" + if (ext.isNotEmpty()) ".$ext" else ".mka"
                        bridge?.registerEntry(entryId) {
                            val pfd = checkNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")) {
                                "Unable to open SAF audio track"
                            }
                            SafParcelFdByteSource(pfd, pfd.statSize)
                        }
                    }
                }
                audio.uriOrPath.startsWith("http://", ignoreCase = true) ||
                    audio.uriOrPath.startsWith("https://", ignoreCase = true) -> {
                    val sameOrigin = io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
                        .sameOriginSchemeHostPort(source.url, audio.uriOrPath)
                    val safeHeaders = if (sameOrigin) audio.headers else emptyMap()
                    val client = PlaybackOkHttpFactory.createPlaybackClient(
                        initialUrl = audio.uriOrPath,
                        redirectPolicy = if (safeHeaders.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW,
                        allowInsecureTls = sameOrigin && source.allowInsecureTls,
                        headers = safeHeaders,
                    )
                    val bridge = ensureLoopbackBridgeForSeq(seq)
                    val ext = audio.displayName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
                    val entryId = "aud_${loopbackEntrySeq.incrementAndGet()}" + if (ext.isNotEmpty()) ".$ext" else ".mka"
                    val u = audio.uriOrPath
                    bridge?.registerEntry(entryId) {
                        HttpRangeByteSource(url = u, headers = safeHeaders, client = client, knownLength = -1L)
                    }
                }
                else -> {
                    val path = if (audio.uriOrPath.startsWith("file://", ignoreCase = true)) {
                        runCatching { Uri.parse(audio.uriOrPath).path }.getOrNull()
                    } else {
                        audio.uriOrPath
                    }
                    path?.takeIf { File(it).let { f -> f.isFile && f.canRead() } }
                }
            }
            if (!targetUrl.isNullOrBlank()) {
                resolved += PendingExternalAudio(
                    pathOrUrl = targetUrl,
                    title = audio.displayName.substringBeforeLast('.').ifBlank { audio.displayName },
                    select = resolved.isEmpty(),
                )
            }
        }
        return resolved
    }

    private fun detachLoopbackAndSessionLocked(expectedSeq: Long? = null): Triple<LoopbackRangeBridge?, PlaybackByteSession?, File?> =
        synchronized(bridgeLock) {
            if (expectedSeq != null && bridgeOwnerSeq != expectedSeq) {
                return@synchronized Triple(null, null, null)
            }
            val b = loopbackBridge; loopbackBridge = null
            val s = activeByteSession; activeByteSession = null
            val m = activePlaylistFile; activePlaylistFile = null
            bridgeOwnerSeq = -1L
            Triple(b, s, m)
        }

    private fun closeDetachedLoopbackAndSession(detached: Triple<LoopbackRangeBridge?, PlaybackByteSession?, File?>) {
        val (oldBridge, oldSession, oldM3u) = detached
        runCatching { oldSession?.abortSession() }
        runCatching { oldBridge?.close() }
        runCatching { oldSession?.close() }
        runCatching { oldM3u?.delete() }
    }

    private fun abortAndCloseLoopbackAndSmb() {
        closeDetachedLoopbackAndSession(detachLoopbackAndSessionLocked())
    }

    // === Android 原生桥（保持 MpvPlayerEngine$MpvEventBridge / MpvLogBridge 类名与 consumer-rules.pro 严格一致） ===

    private inner class AndroidNativeMpv(
        private val raw: MPVLib,
    ) : NativeMpv {
        private var eventBridge: MpvEventBridge? = null
        private var logBridge: MpvLogBridge? = null

        override fun requestLogMessages(minLevel: String): Int = raw.requestLogMessages(minLevel)

        override fun setOptionString(name: String, value: String) {
            raw.setOptionString(name, value)
        }
        override fun init() = raw.init()

        override fun attachBridges(sink: NativeMpvEventSink) {
            val eb = MpvEventBridge(this, sink).also { eventBridge = it }
            val lb = MpvLogBridge(this, sink).also { logBridge = it }
            raw.addObserver(eb)
            raw.addLogObserver(lb)
        }

        override fun deactivateBridges() {
            eventBridge?.active = false
            logBridge?.active = false
        }

        override fun observeProperty(name: String, format: Int) = raw.observeProperty(name, format)
        override fun attachSurface(surface: Any) = raw.attachSurface(surface as Surface)
        override fun detachSurface() = raw.detachSurface()
        override fun destroy() = raw.destroy()
        override fun command(args: Array<String>) = raw.command(args)
        override fun setPropertyString(name: String, value: String) = raw.setPropertyString(name, value)
        override fun setPropertyBoolean(name: String, value: Boolean) = raw.setPropertyBoolean(name, value)
        override fun setPropertyInt(name: String, value: Int) = raw.setPropertyInt(name, value)
        override fun setPropertyDouble(name: String, value: Double) = raw.setPropertyDouble(name, value)
        override fun getPropertyString(name: String): String? = raw.getPropertyString(name)
        override fun getPropertyInt(name: String): Int? = raw.getPropertyInt(name)
        override fun getPropertyDouble(name: String): Double? = raw.getPropertyDouble(name)
        override fun getPropertyBoolean(name: String): Boolean? = raw.getPropertyBoolean(name)
    }

    private inner class MpvEventBridge(
        private val owner: NativeMpv,
        private val sink: NativeMpvEventSink,
    ) : MPVLib.EventObserver {
        @Volatile var active: Boolean = true

        override fun event(eventId: Int) {
            if (!active || actor.released) return
            sink.onNativeEvent(owner, eventId)
        }

        override fun eventEndFile(reason: Int, error: Int) {
            if (!active || actor.released) return
            sink.onNativeEndFile(owner, reason, error)
        }

        override fun eventProperty(property: String) = Unit

        override fun eventProperty(property: String, value: Long) {
            if (!active || actor.released) return
            sink.onNativeProperty(owner, property, value)
        }

        override fun eventProperty(property: String, value: Double) {
            if (!active || actor.released) return
            if (property == "time-pos") {
                sink.onFastTimePos(owner, (value * 1000.0).toLong())
            } else {
                sink.onNativeProperty(owner, property, value)
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (!active || actor.released) return
            sink.onNativeProperty(owner, property, value)
        }

        override fun eventProperty(property: String, value: String) {
            if (!active || actor.released) return
            sink.onNativeProperty(owner, property, value)
        }
    }

    private inner class MpvLogBridge(
        private val owner: NativeMpv,
        private val sink: NativeMpvEventSink,
    ) : MPVLib.LogObserver {
        @Volatile var active: Boolean = true

        override fun logMessage(prefix: String, level: Int, text: String) {
            if (!active || actor.released || !actor.logsEnabled) return
            if (level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
                sink.onNativeErrorLog(owner, prefix, level, text)
            }
            val levelStr = when (level) {
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_FATAL -> "fatal"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR -> "error"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN -> "warn"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_INFO -> "info"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_V -> "v"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_DEBUG -> "debug"
                MPVLib.MpvLogLevel.MPV_LOG_LEVEL_TRACE -> "trace"
                else -> "?"
            }
            logger?.log(levelStr, prefix, text)
        }
    }
}

private data class MpvLoadGateState(
    val generation: Long = 0L,
    val terminalStatus: PlaybackStatus? = null,
)

internal fun resolveMpvEndFileError(
    recentLoadError: String?,
    awaitingFileLoad: Boolean,
    replacingFile: Boolean,
    released: Boolean,
    context: Context? = null,
): String? {
    val cleanedError = recentLoadError?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanedError != null && !replacingFile) return cleanedError
    if (awaitingFileLoad && !replacingFile && !released) {
        return context?.localizedStringOrFallback(
            R.string.player_err_mpv_code_open_failed,
            "Failed to open media",
        ) ?: "Failed to open media"
    }
    return null
}

/** 无锁终态门：先写可见状态再发布终态信号（happens-before），迟到 FILE_LOADED 不得覆盖已发布的 ERROR。 */
internal class MpvLoadReadyGate {
    private val state = MutableStateFlow(MpvLoadGateState())

    fun onLoadStarted() {
        state.update { MpvLoadGateState(generation = it.generation + 1L) }
    }

    fun publishError(action: () -> Unit = {}): Long {
        action()
        return state.updateAndGet { it.copy(terminalStatus = PlaybackStatus.ERROR) }.generation
    }

    fun tryPublishReady(action: () -> Unit = {}): Boolean {
        while (true) {
            val current = state.value
            if (current.terminalStatus == PlaybackStatus.ERROR) return false
            action()
            if (state.compareAndSet(current, current.copy(terminalStatus = PlaybackStatus.READY))) {
                return true
            }
        }
    }

    fun shouldPublishTerminalEvent(): Boolean = state.value.terminalStatus != PlaybackStatus.ERROR

    suspend fun awaitCurrentTerminal(): PlaybackStatus {
        val current = state.value
        val targetGeneration = if (current.generation > 0L) {
            current.generation
        } else {
            state.first { it.generation > 0L }.generation
        }
        return state.first {
            it.generation == targetGeneration && it.terminalStatus != null
        }.terminalStatus!!
    }
}

internal fun resolveUpdatedHdrInfo(
    gamma: String?,
    primaries: String?,
    maxCll: Double,
    existing: HdrInfo?,
    colormatrix: String? = null,
    dolbyVisionProfile: Int? = null,
): HdrInfo? {
    val effColormatrix = colormatrix?.takeIf { it.isNotBlank() } ?: existing?.colormatrix
    val effDvProfile = dolbyVisionProfile ?: existing?.dolbyVisionProfile
    val isDv = effColormatrix.equals("dolbyvision", ignoreCase = true) || effDvProfile != null
    val isHdr = gamma == "pq" || gamma == "hlg" || isDv
    return when {
        isHdr -> HdrInfo(
            isHDR = true,
            gamma = gamma?.takeIf { it.isNotBlank() } ?: existing?.gamma,
            primaries = primaries?.takeIf { it.isNotBlank() } ?: existing?.primaries,
            maxCll = if (maxCll > 0.0) maxCll else (existing?.maxCll ?: 0.0),
            colormatrix = effColormatrix,
            dolbyVisionProfile = effDvProfile,
        )
        !gamma.isNullOrBlank() -> null
        else -> existing
    }
}

internal class MpvNativeFileReplaceTracker {
    private var activeNativeFiles: Int = 0
    private var pendingReplacedEndFiles: Int = 0
    private var abortingOldSource: Boolean = false

    val isReplacingActive: Boolean
        get() = pendingReplacedEndFiles > 0 || abortingOldSource

    fun onBeginSourceSwitch() {
        if (activeNativeFiles > 0) abortingOldSource = true
    }

    fun onNativeLoadDispatched(): Boolean {
        val replacing = activeNativeFiles > 0
        pendingReplacedEndFiles = if (replacing) activeNativeFiles else 0
        abortingOldSource = false
        activeNativeFiles += 1
        return replacing
    }

    fun onFileLoaded() {
        pendingReplacedEndFiles = 0
        abortingOldSource = false
        activeNativeFiles = 1
    }

    fun onEndFile(): Boolean {
        activeNativeFiles = (activeNativeFiles - 1).coerceAtLeast(0)
        return when {
            pendingReplacedEndFiles > 0 -> {
                pendingReplacedEndFiles--
                true
            }
            abortingOldSource -> {
                abortingOldSource = false
                true
            }
            else -> false
        }
    }
}

internal fun extractMpvLoadLogError(
    prefix: String,
    level: Int,
    errorThresholdLevel: Int,
    text: String,
    awaitingFileLoad: Boolean,
    replacingFile: Boolean,
): String? {
    if (!awaitingFileLoad || replacingFile || level > errorThresholdLevel) return null
    val trimmed = text.trim()
    if (trimmed.isEmpty() ||
        trimmed.contains("property unavailable") ||
        trimmed.contains("property not found")
    ) {
        return null
    }
    return if (prefix.isNotBlank()) "$prefix: $trimmed" else trimmed
}
