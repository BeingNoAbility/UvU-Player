package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ln
import kotlin.math.roundToInt

/** 可测原生 mpv 句柄抽象（生产实现包装 libmpv-android [MPVLib]，JVM 契约测试可注入模拟实现）。 */
internal interface NativeMpv {
    fun requestLogMessages(minLevel: String): Int
    fun setOptionString(name: String, value: String)
    fun init()
    fun attachBridges(sink: NativeMpvEventSink)
    fun deactivateBridges()
    fun observeProperty(name: String, format: Int)
    fun attachSurface(surface: Any)
    fun detachSurface()
    fun destroy()
    fun command(args: Array<String>)
    fun setPropertyString(name: String, value: String)
    fun setPropertyBoolean(name: String, value: Boolean)
    fun setPropertyInt(name: String, value: Int)
    fun setPropertyDouble(name: String, value: Double)
    fun getPropertyString(name: String): String?
    fun getPropertyInt(name: String): Int?
    fun getPropertyDouble(name: String): Double?
    fun getPropertyBoolean(name: String): Boolean?
}

internal fun interface NativeMpvFactory {
    fun create(): NativeMpv?
}

internal interface NativeMpvEventSink {
    fun onNativeEvent(owner: NativeMpv, eventId: Int)
    fun onNativeEndFile(owner: NativeMpv, reason: Int, error: Int)
    fun onNativeProperty(owner: NativeMpv, name: String, value: Any?)
    fun onFastTimePos(owner: NativeMpv, positionMs: Long)
    fun onNativeErrorLog(owner: NativeMpv, prefix: String, level: Int, text: String)
}

internal data class SurfaceSize(val width: Int, val height: Int)

/** Actor 顶层可变槽（跨 Idle / Ready / Failed 持久保活，防冷启与后台恢复黑屏）。 */
internal data class SurfaceSlot(
    val current: Any? = null,
    val attached: Boolean = false,
    val latestSize: SurfaceSize? = null,
    val appliedSize: SurfaceSize? = null,
) {
    val pendingSize: SurfaceSize?
        get() = if (current != null && attached) latestSize?.takeIf { it != appliedSize } else null
}

internal sealed interface EnginePhase {
    data object Idle : EnginePhase
    data class Ready(
        val mpv: NativeMpv,
        val profile: MpvLaunchProfile,
        var config: PlayerConfig,
        val nativeFileSlots: MpvNativeFileReplaceTracker = MpvNativeFileReplaceTracker(),
        var activeLoad: ActiveLoad? = null,
    ) : EnginePhase
    data class Failed(val message: String) : EnginePhase
    data object Released : EnginePhase
}

internal enum class EnginePhaseSnapshot { IDLE, INITIALIZING, READY, FAILED, RELEASED }

internal data class PendingInitialStart(
    val positionMs: Long?,
    val autoUnpause: Boolean,
    val completion: CompletableDeferred<Boolean>,
)

internal data class PendingExternalAudio(
    val pathOrUrl: String,
    val title: String?,
    val select: Boolean,
)

internal data class ActiveLoad(
    val loadId: Long,
    val url: String,
    var awaitingFileLoad: Boolean = true,
    var nativeDispatched: Boolean = false,
    var recentMpvLoadError: String? = null,
    var subDelaySec: Double = 0.0,
    var audioDelaySec: Double = 0.0,
    var videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    var videoZoom: String = "0.000",
    var desiredPaused: Boolean? = null,
    var unconfirmedSeekMs: Long? = null,
    val pendingExternalAudios: List<PendingExternalAudio> = emptyList(),
    val pendingInitialStarts: MutableList<PendingInitialStart> = mutableListOf(),
)

/**
 * 瘦身版 MPV 兼容核配置映射表（2 个静态 Profile，零播中 Vulkan/OpenGL 冷重建）：
 * - [MpvLaunchProfile.COMPAT_SW]：`vo=gpu` + `opengl` + `bilinear` + `dither-depth=no` + `deband=no`；
 * - [MpvLaunchProfile.DV5_TONEMAP]：`vo=gpu-next` + `opengl`（`libplacebo` MMR 色彩重塑）。
 */
internal object MpvConfigSpec {
    private val ALLOWED_LOG_LEVELS = setOf("no", "fatal", "error", "warn", "info", "v", "debug", "trace")

    /** 白名单归一化 mpv 日志级别：默认关闭诊断日志时恒返回 `"no"`（严格执行 CR-017）。 */
    fun resolveLogLevel(enableLogs: Boolean, rawLogLevel: String): String {
        if (!enableLogs) return "no"
        val normalized = rawLogLevel.trim().lowercase()
        return if (normalized in ALLOWED_LOG_LEVELS) normalized else "info"
    }

    fun initOptions(
        config: PlayerConfig,
        profile: MpvLaunchProfile,
        isConstrainedMemory: Boolean,
    ): List<Pair<String, String>> = buildList(26) {
        val vo = if (profile == MpvLaunchProfile.DV5_TONEMAP) "gpu-next" else "gpu"
        add("vo" to vo)
        add("gpu-context" to "android")
        add("gpu-api" to "opengl")
        add("scale" to "bilinear")
        add("cscale" to "bilinear")
        add("dscale" to "bilinear")
        add("dither-depth" to "no")
        add("deband" to "no")
        add("audio-channels" to "7.1,5.1,stereo")
        add("audio-pitch-correction" to "yes")
        add("volume-max" to "200")
        add("audio-spdif" to resolveAudioSpdifOption(config.audioPassthroughMode))
        add("cache" to "yes")
        add("demuxer-seekable-cache" to "yes")
        add("cache-on-disk" to "no")
        add("vd-lavc-threads" to "0")
        add("framedrop" to "vo")
        add("keepaspect" to "yes")
        add("panscan" to "0")
        add("video-scale-x" to "1")
        add("video-scale-y" to "1")
        add("video-zoom" to "0")
        add("sub-scale-by-window" to "yes")
        add("sub-use-margins" to "yes")
        add("keep-open" to "yes")
        add("pause" to "yes")
        add("network-timeout" to "30")

        val effectiveCacheMb = if (isConstrainedMemory) config.cacheSize.coerceAtMost(24) else config.cacheSize
        add("demuxer-max-bytes" to "${effectiveCacheMb}MiB")
        add("demuxer-max-back-bytes" to "${(effectiveCacheMb / 2).coerceIn(8, 32)}MiB")
        add("cache-secs" to "${PlayerConfig.DEFAULT_CACHE_SECS}")

        val effectiveHwdec = resolveEffectiveHwdec(config.hwdec, profile)
        add("hwdec" to effectiveHwdec)
        add("ao" to config.audioOutput)
        add("target-colorspace-hint" to "no")
        add("tone-mapping" to "auto")
        add("hdr-compute-peak" to "auto")
        // 统一关闭 mpv 内置 sub-auto，完全交由 App 同目录外挂字幕加载器受控挂载（防开关为关时绕过或重复挂轨）
        add("sub-auto" to "no")
        add("sub-codepage" to config.subCodepage)
        appendSubtitleStyleStringProperties(this, config, previousConfig = null)
    }

    internal fun resolveAudioSpdifOption(mode: AudioPassthroughMode): String = when (mode) {
        AudioPassthroughMode.OFF -> ""
        AudioPassthroughMode.AUTO,
        AudioPassthroughMode.FORCE,
        -> "ac3,eac3,dts,dts-hd,truehd"
    }

    internal fun resolveEffectiveHwdec(requestedHwdec: String, profile: MpvLaunchProfile): String = when {
        // 实机实证：Android MediaCodec (`mediacodec-copy`) 剥离 DV Profile 5 NAL 62 RPU 侧数据，
        // 导致 libplacebo 无法重塑 IPTPQc2 而偏绿/紫；DV5_TONEMAP 固定走 FFmpeg 软解保留完整 RPU 交给 gpu-next MMR 重塑。
        profile == MpvLaunchProfile.DV5_TONEMAP -> "no"
        requestedHwdec == "no" -> "no"
        requestedHwdec == "mediacodec-copy" -> "mediacodec-copy"
        else -> "mediacodec" // 默认零拷贝 mediacodec（低端 32 位电视免拷回内存）
    }

    fun runtimeProperties(
        config: PlayerConfig,
        previousConfig: PlayerConfig? = null,
        isConstrainedMemory: Boolean = false,
        profile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW,
    ): List<Pair<String, String>> = buildList(14) {
        if (previousConfig != null && previousConfig.hwdec != config.hwdec && profile != MpvLaunchProfile.DV5_TONEMAP) {
            add("hwdec" to resolveEffectiveHwdec(config.hwdec, profile))
        }
        if (previousConfig == null || previousConfig.audioOutput != config.audioOutput) {
            add("ao" to config.audioOutput)
        }
        if (previousConfig == null || previousConfig.audioPassthroughMode != config.audioPassthroughMode) {
            add("audio-spdif" to resolveAudioSpdifOption(config.audioPassthroughMode))
        }
        if (previousConfig == null || previousConfig.cacheSize != config.cacheSize) {
            val effectiveCacheMb = if (isConstrainedMemory) config.cacheSize.coerceAtMost(24) else config.cacheSize
            add("demuxer-max-bytes" to "${effectiveCacheMb}MiB")
            add("demuxer-max-back-bytes" to "${(effectiveCacheMb / 2).coerceIn(8, 32)}MiB")
        }
        appendSubtitleStyleStringProperties(this, config, previousConfig)
    }

    private fun appendSubtitleStyleStringProperties(
        target: MutableList<Pair<String, String>>,
        config: PlayerConfig,
        previousConfig: PlayerConfig?,
    ) {
        if (previousConfig == null || previousConfig.subtitleStyleOverride != config.subtitleStyleOverride) {
            target += "sub-ass-override" to config.subtitleStyleOverride
        }
        if ((previousConfig == null && config.subtitleFont.isNotEmpty()) ||
            (previousConfig != null && previousConfig.subtitleFont != config.subtitleFont)
        ) {
            target += "sub-font" to config.subtitleFont
        }
        if ((previousConfig == null && !config.subtitleFontDir.isNullOrBlank()) ||
            (previousConfig != null && previousConfig.subtitleFontDir != config.subtitleFontDir)
        ) {
            target += "sub-fonts-dir" to config.subtitleFontDir.orEmpty()
        }
        if (previousConfig == null || previousConfig.subtitleScale != config.subtitleScale) {
            target += "sub-scale" to config.subtitleScale.toString()
        }
        if (previousConfig == null || previousConfig.subtitleColor != config.subtitleColor) {
            target += "sub-color" to config.subtitleColor
        }
        if (previousConfig == null || previousConfig.subtitleBorderSize != config.subtitleBorderSize) {
            target += "sub-border-size" to config.subtitleBorderSize.toString()
        }
        if (previousConfig == null) {
            target += "sub-bold" to if (config.subtitleBold) "yes" else "no"
        }
        if (previousConfig == null || previousConfig.subtitlePosition != config.subtitlePosition) {
            target += "sub-pos" to config.subtitlePosition.coerceIn(0, 100).toString()
        }
        if (previousConfig == null || previousConfig.subtitleBackgroundBox != config.subtitleBackgroundBox) {
            target += "sub-border-style" to if (config.subtitleBackgroundBox) "opaque-box" else "outline-and-shadow"
            target += "sub-back-color" to if (config.subtitleBackgroundBox) "#99000000" else "#00000000"
        }
        if (previousConfig == null || previousConfig.secondarySubtitlePosition != config.secondarySubtitlePosition) {
            target += "secondary-sub-pos" to config.secondarySubtitlePosition.coerceIn(0, 100).toString()
        }
    }
}

internal sealed interface EngineCmd {
    sealed interface Native : EngineCmd {
        val owner: NativeMpv
        data class Event(override val owner: NativeMpv, val eventId: Int) : Native
        data class EndFile(override val owner: NativeMpv, val reason: Int, val error: Int) : Native
        data class Property(override val owner: NativeMpv, val name: String, val value: Any?) : Native
        data class ErrorLog(override val owner: NativeMpv, val prefix: String, val level: Int, val text: String) : Native
        data class PositionConfirmed(override val owner: NativeMpv, val positionMs: Long) : Native
    }

    sealed interface User : EngineCmd {
        data class Action(val run: MpvEngineActor.() -> Unit) : User
        data class BeginSourceSwitch(val completion: CompletableDeferred<Unit>) : User
        data class StartPlaybackAt(
            val positionMs: Long?,
            val autoUnpause: Boolean,
            val completion: CompletableDeferred<Boolean>,
        ) : User
        data class ReadLiveStats(val completion: CompletableDeferred<LivePlaybackStats>) : User
        data object Release : User
    }
}

/**
 * 瘦身版单线程双通道兼容核 Actor（~500 行，彻底移除 1,000+ 行 Vulkan/OpenGL 冷重建与 FD 代理）：
 * - 独占线程 `mpv-actor-<id>` 串行执行全部 native 调用，0 内部锁、0 AB-BA 死锁；
 * - 保留 `onSurfaceDestroyed` 不调 `MPVLib.detachSurface()` 护栏（防止 `vo=gpu-next` 后台恢复黑屏）；
 * - 倍速 `!= 1.0x` 才按需挂载 `scaletempo2`，默认 `1.0x` 省去 32 位电视音频重采样开销；
 * - 远程 SMB / WebDAV / SAF 统一由上层经 `LoopbackRangeBridge` 喂入标准 `http://127.0.0.1` URL。
 */
internal class MpvEngineActor(
    private val nativeFactory: NativeMpvFactory,
    private val isConstrainedMemory: () -> Boolean,
    private val logger: AppLogger?,
    @Suppress("UNUSED_PARAMETER") ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val androidContext: Context? = null,
) : NativeMpvEventSink {

    private val actorId = nextActorId.incrementAndGet()
    private val actorExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpv-actor-$actorId").apply { isDaemon = true }
    }
    private val actorDispatcher = actorExecutor.asCoroutineDispatcher()
    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)

    private val nativeEvents = Channel<EngineCmd.Native>(Channel.UNLIMITED)
    private val commands = Channel<EngineCmd.User>(Channel.UNLIMITED)

    private val loadIdCounter = AtomicLong(0L)
    private val releaseRequested = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()
    private val loadReadyGate = MpvLoadReadyGate()

    @Volatile var released: Boolean = false
        private set
    @Volatile var logsEnabled: Boolean = false
        private set
    @Volatile private var phaseSnapshot: EnginePhaseSnapshot = EnginePhaseSnapshot.IDLE
    @Volatile private var activeNativeOwner: NativeMpv? = null
    @Volatile private var hasUnconfirmedSeek: Boolean = false
    private var lastDiagDecoderKey: String = ""

    // 仅由 mpv-actor-<id> 单线程访问
    private var surface: SurfaceSlot = SurfaceSlot()
    private var nativeHasSurface: Boolean = false
    private var phase: EnginePhase = EnginePhase.Idle
    private var launchProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW
    private var scaletempoActive: Boolean = false
    private var nightDrcActive: Boolean = false
    private var desiredVolume: Int? = null
    private var desiredMuted: Boolean? = null
    private var activeSecondarySubId: Int? = null
    private var lastSubtitleStyle: SubtitleStyleConfig = SubtitleStyleConfig()

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()
    private val _mediaInfo = MutableStateFlow<MediaInfo?>(null)
    val mediaInfo: StateFlow<MediaInfo?> = _mediaInfo.asStateFlow()
    private val _tracks = MutableStateFlow(TrackList())
    val tracks: StateFlow<TrackList> = _tracks.asStateFlow()
    private val _chapters = MutableStateFlow<List<ChapterInfo>>(emptyList())
    val chapters: StateFlow<List<ChapterInfo>> = _chapters.asStateFlow()
    private val _surfaceAttached = MutableStateFlow(false)
    val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    init {
        actorScope.launch { runActorLoop() }
    }

    fun needsInit(): Boolean = phaseSnapshot == EnginePhaseSnapshot.IDLE || phaseSnapshot == EnginePhaseSnapshot.FAILED

    fun currentProfile(): MpvLaunchProfile = launchProfile

    fun emitUserMessage(message: String) {
        _userMessages.tryEmit(message)
    }

    fun postAction(block: MpvEngineActor.() -> Unit) {
        if (releaseRequested.get()) return
        commands.trySend(EngineCmd.User.Action(block))
    }

    fun submitInit(config: PlayerConfig, profile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW) {
        if (releaseRequested.get()) return
        launchProfile = profile
        phaseSnapshot = EnginePhaseSnapshot.INITIALIZING
        postAction { initOnActor(config, profile) }
    }

    fun submitApplyRuntimeConfig(config: PlayerConfig) {
        postAction { applyRuntimeConfigOnActor(config) }
    }

    fun submitLoad(
        url: String,
        orderedChaptersPlaylistPath: String? = null,
        profile: MpvLaunchProfile? = null,
    ) {
        if (releaseRequested.get()) return
        val newLoadId = loadIdCounter.incrementAndGet()
        loadReadyGate.onLoadStarted()
        postAction {
            loadOnActor(newLoadId, url, orderedChaptersPlaylistPath, profile)
        }
    }

    /**
     * 供异步准备 URL/Loopback 的调用方同步推进 [loadReadyGate] 与占位 [ActiveLoad]：
     * 保证 `MpvPlayerEngine.load()` 返回瞬间 `awaitCurrentLoadTerminal()` 已等待新代次、
     * 且早到的 `startPlaybackAt()` 排队挂起而非撞上上一集残余状态或 `activeLoad == null`。
     */
    fun prepareAsyncLoad(): Long {
        if (releaseRequested.get()) return -1L
        val newLoadId = loadIdCounter.incrementAndGet()
        loadReadyGate.onLoadStarted()
        postAction {
            if (newLoadId != loadIdCounter.get()) return@postAction
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
            ready.activeLoad = ActiveLoad(loadId = newLoadId, url = "", awaitingFileLoad = true)
        }
        return newLoadId
    }

    fun dispatchPreparedLoad(
        loadId: Long,
        url: String,
        orderedChaptersPlaylistPath: String? = null,
        profile: MpvLaunchProfile? = null,
        externalAudios: List<PendingExternalAudio> = emptyList(),
    ) {
        if (releaseRequested.get()) return
        postAction {
            if (loadId != loadIdCounter.get()) return@postAction
            loadOnActor(loadId, url, orderedChaptersPlaylistPath, profile, externalAudios)
        }
    }

    fun failPreparedLoad(loadId: Long, message: String) {
        if (releaseRequested.get() || loadId != loadIdCounter.get()) return
        forceError(message)
    }

    suspend fun beginSourceSwitch() {
        if (releaseRequested.get()) return
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(EngineCmd.User.BeginSourceSwitch(done)).isSuccess) {
            done.await()
        }
    }

    suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean = true): Boolean {
        if (releaseRequested.get()) return false
        val done = CompletableDeferred<Boolean>()
        if (!commands.trySend(EngineCmd.User.StartPlaybackAt(positionMs, autoUnpause, done)).isSuccess) {
            return false
        }
        return done.await()
    }

    suspend fun readLiveStats(timeoutMs: Long = 200L): LivePlaybackStats {
        if (releaseRequested.get() || phaseSnapshot != EnginePhaseSnapshot.READY) return LivePlaybackStats()
        val done = CompletableDeferred<LivePlaybackStats>()
        if (!commands.trySend(EngineCmd.User.ReadLiveStats(done)).isSuccess) return LivePlaybackStats()
        return withTimeoutOrNull(timeoutMs) { done.await() } ?: LivePlaybackStats()
    }

    fun forceError(message: String) {
        if (releaseRequested.get()) return
        loadReadyGate.publishError {
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = message, buffering = false, paused = true) }
        }
        postAction {
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
            runCatching { ready.mpv.command(arrayOf("stop")) }
        }
    }

    suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = loadReadyGate.awaitCurrentTerminal()

    fun releaseAsync(): Deferred<Unit> {
        if (releaseRequested.compareAndSet(false, true)) {
            released = true
            phaseSnapshot = EnginePhaseSnapshot.RELEASED
            activeNativeOwner?.deactivateBridges()
            loadReadyGate.publishError {}
            if (!commands.trySend(EngineCmd.User.Release).isSuccess) {
                releaseDone.complete(Unit)
            }
        }
        return releaseDone
    }

    // ==================== NativeMpvEventSink (mpv event_thread -> UNLIMITED Channel) ====================

    override fun onNativeEvent(owner: NativeMpv, eventId: Int) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.Event(owner, eventId))
    }

    override fun onNativeEndFile(owner: NativeMpv, reason: Int, error: Int) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.EndFile(owner, reason, error))
    }

    override fun onNativeProperty(owner: NativeMpv, name: String, value: Any?) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.Property(owner, name, value))
    }

    override fun onFastTimePos(owner: NativeMpv, positionMs: Long) {
        if (released || owner !== activeNativeOwner) return
        if (hasUnconfirmedSeek) {
            nativeEvents.trySend(EngineCmd.Native.PositionConfirmed(owner, positionMs))
            return
        }
        _position.value = positionMs.coerceAtLeast(0L)
    }

    override fun onNativeErrorLog(owner: NativeMpv, prefix: String, level: Int, text: String) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.ErrorLog(owner, prefix, level, text))
    }

    // ==================== Actor Loop ====================

    private suspend fun runActorLoop() {
        try {
            while (true) {
                val cmd = selectUnbiased<EngineCmd> {
                    nativeEvents.onReceive { it }
                    commands.onReceive { it }
                }
                when (cmd) {
                    is EngineCmd.Native -> handleNativeCmd(cmd)
                    is EngineCmd.User.Action -> runCatching { cmd.run(this) }.onFailure { logActorError("action", it) }
                    is EngineCmd.User.BeginSourceSwitch -> {
                        beginSourceSwitchOnActor()
                        cmd.completion.complete(Unit)
                    }
                    is EngineCmd.User.StartPlaybackAt -> handleStartPlaybackAt(cmd)
                    is EngineCmd.User.ReadLiveStats -> cmd.completion.complete(readLiveStatsOnActor())
                    EngineCmd.User.Release -> {
                        destroyNativeOnActor()
                        phase = EnginePhase.Released
                        phaseSnapshot = EnginePhaseSnapshot.RELEASED
                        break
                    }
                }
            }
        } catch (_: CancellationException) {
            destroyNativeOnActor()
        } finally {
            // 关闭并排空 commands 队列，防止并发排队的 StartPlaybackAt/BeginSourceSwitch/Destroy 永久挂起
            commands.close()
            while (true) {
                val pending = commands.tryReceive().getOrNull() ?: break
                when (pending) {
                    is EngineCmd.User.BeginSourceSwitch -> pending.completion.complete(Unit)
                    is EngineCmd.User.StartPlaybackAt -> pending.completion.complete(false)
                    is EngineCmd.User.ReadLiveStats -> pending.completion.complete(LivePlaybackStats())
                    else -> Unit
                }
            }
            releaseDone.complete(Unit)
            actorScope.cancel()
            actorExecutor.shutdown()
        }
    }

    // ==================== Init / Load / Destroy ====================

    private fun initOnActor(config: PlayerConfig, profile: MpvLaunchProfile) {
        val current = phase
        if (current is EnginePhase.Ready) {
            if (current.profile == profile) {
                applyRuntimeConfigOnActor(config)
                return
            }
            // Profile changed between episodes (e.g. COMPAT_SW <-> DV5_TONEMAP): recreate cleanly before load
            destroyNativeOnActor()
        }

        val mpv = runCatching { nativeFactory.create() }.getOrElse { err ->
            val msg = err.message.orEmpty()
            failInit(
                androidContext?.localizedStringOrFallback(
                    R.string.player_err_mpv_create_failed,
                    "Failed to create compatibility engine: $msg",
                    msg,
                ) ?: "Failed to create compatibility engine: $msg",
            )
            return
        }
        if (mpv == null) {
            failInit(
                androidContext?.localizedStringOrFallback(
                    R.string.player_err_mpv_create_null,
                    "Failed to create compatibility engine (MPVLib.create returned null)",
                ) ?: "Failed to create compatibility engine (MPVLib.create returned null)",
            )
            return
        }

        try {
            // CR-017 严格顺序：紧跟 create() 之后、任何 setOptionString() 与 init() 之前立即设置日志级别。
            // v1.1.0 在 init() 之前不启动 event_thread，提前设为 "no" 可 100% 阻断默认 Release 原始 logcat 泄漏。
            logsEnabled = config.enableLogs
            val effectiveLogLevel = MpvConfigSpec.resolveLogLevel(config.enableLogs, config.logLevel)
            val logRc = runCatching { mpv.requestLogMessages(effectiveLogLevel) }.getOrDefault(-1)
            if (logRc != 0 && config.enableLogs) {
                logger?.appEvent("MpvActor", "requestLogMessages failed (rc=$logRc)", LogLevel.WARN)
            }

            val options = MpvConfigSpec.initOptions(
                config = config,
                profile = profile,
                isConstrainedMemory = isConstrainedMemory(),
            )
            for ((k, v) in options) {
                runCatching { mpv.setOptionString(k, v) }
            }
            mpv.init()
            activeNativeOwner = mpv
            mpv.attachBridges(this)
            observeCoreProperties(mpv)

            phase = EnginePhase.Ready(mpv = mpv, profile = profile, config = config)
            launchProfile = profile
            lastSubtitleStyle = config.toSubtitleStyleConfig(lastSubtitleStyle.hdrBrightness)
            scaletempoActive = false
            if (nightDrcActive) {
                rebuildAudioFiltersOnActor(mpv, config)
            }
            desiredVolume?.let { vol ->
                runCatching { mpv.setPropertyDouble("volume", vol.toDouble()) }
            }
            desiredMuted?.let { muted ->
                runCatching { mpv.setPropertyBoolean("mute", muted) }
            }
            phaseSnapshot = EnginePhaseSnapshot.READY

            // Re-attach existing SurfaceSlot if SurfaceView arrived before init
            surface.current?.let { s ->
                attachSurfaceToMpv(mpv, s)
            }
        } catch (err: Throwable) {
            runCatching { mpv.deactivateBridges() }
            runCatching { mpv.destroy() }
            activeNativeOwner = null
            val msg = err.message.orEmpty()
            failInit(
                androidContext?.localizedStringOrFallback(
                    R.string.player_err_mpv_init_failed,
                    "Compatibility engine initialization failed: $msg",
                    msg,
                ) ?: "Compatibility engine initialization failed: $msg",
            )
        }
    }

    private fun failInit(message: String) {
        phase = EnginePhase.Failed(message)
        phaseSnapshot = EnginePhaseSnapshot.FAILED
        loadReadyGate.publishError {
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = message, buffering = false, paused = true) }
        }
    }

    private fun observeCoreProperties(mpv: NativeMpv) {
        mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("speed", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("volume", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("mute", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("chapter-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        mpv.observeProperty("video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    }

    private fun applyRuntimeConfigOnActor(config: PlayerConfig) {
        val ready = phase as? EnginePhase.Ready ?: return
        if (ready.config.enableLogs != config.enableLogs || ready.config.logLevel != config.logLevel) {
            logsEnabled = config.enableLogs
            val effectiveLogLevel = MpvConfigSpec.resolveLogLevel(config.enableLogs, config.logLevel)
            val logRc = runCatching { ready.mpv.requestLogMessages(effectiveLogLevel) }.getOrDefault(-1)
            if (logRc != 0 && config.enableLogs) {
                logger?.appEvent("MpvActor", "runtime requestLogMessages failed (rc=$logRc)", LogLevel.WARN)
            }
        }
        val props = MpvConfigSpec.runtimeProperties(config, ready.config, isConstrainedMemory(), ready.profile)
        for ((k, v) in props) {
            runCatching { ready.mpv.setPropertyString(k, v) }
        }
        if (ready.config.subtitleBold != config.subtitleBold) {
            runCatching { ready.mpv.setPropertyBoolean("sub-bold", config.subtitleBold) }
        }
        lastSubtitleStyle = config.toSubtitleStyleConfig(lastSubtitleStyle.hdrBrightness)
        ready.config = config
    }

    private fun PlayerConfig.toSubtitleStyleConfig(hdrBrightness: Float): SubtitleStyleConfig = SubtitleStyleConfig(
        font = subtitleFont,
        fontDir = subtitleFontDir,
        scale = subtitleScale,
        color = subtitleColor,
        borderSize = subtitleBorderSize,
        bold = subtitleBold,
        styleOverride = subtitleStyleOverride,
        hdrBrightness = hdrBrightness,
        position = subtitlePosition,
        backgroundBox = subtitleBackgroundBox,
        secondaryPosition = secondarySubtitlePosition,
        secondaryScale = secondarySubtitleScale,
    )

    private fun beginSourceSwitchOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
        ready.activeLoad = null
        hasUnconfirmedSeek = false
        ready.nativeFileSlots.onBeginSourceSwitch()
        runCatching { ready.mpv.command(arrayOf("stop")) }
    }

    private fun loadOnActor(
        loadId: Long,
        url: String,
        orderedChaptersPlaylistPath: String?,
        requestedProfile: MpvLaunchProfile?,
        externalAudios: List<PendingExternalAudio> = emptyList(),
    ) {
        var ready = phase as? EnginePhase.Ready
        // 保留在 prepareAsyncLoad() 占位期间已提前排队的 startPlaybackAt() 等待者，防止切 profile 重建或替换 ActiveLoad 时误 fail
        val preservedPendingStarts = if (ready?.activeLoad?.loadId == loadId) {
            ready.activeLoad?.pendingInitialStarts?.let { list ->
                val copy = list.toMutableList()
                list.clear()
                copy
            } ?: mutableListOf()
        } else {
            mutableListOf()
        }
        if (ready != null && requestedProfile != null && ready.profile != requestedProfile) {
            val savedCfg = ready.config
            initOnActor(savedCfg, requestedProfile)
            ready = phase as? EnginePhase.Ready
        }
        if (ready == null) {
            preservedPendingStarts.forEach { it.completion.complete(false) }
            loadReadyGate.publishError {
                val errMsg = androidContext?.localizedStringOrFallback(
                    R.string.player_err_mpv_not_initialized,
                    "Compatibility engine is not initialized",
                ) ?: "Compatibility engine is not initialized"
                _state.update { it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false) }
            }
            return
        }

        if (ready.activeLoad?.loadId != loadId) {
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
        }
        val active = ActiveLoad(
            loadId = loadId,
            url = url,
            pendingExternalAudios = externalAudios,
            pendingInitialStarts = preservedPendingStarts,
        )
        ready.activeLoad = active
        hasUnconfirmedSeek = false
        lastDiagDecoderKey = ""
        _mediaInfo.value = null
        _position.value = 0L
        _tracks.value = TrackList()
        _chapters.value = emptyList()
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

        runCatching {
            // 切集清零原生字幕/音频延迟与副字幕状态，防止上一集偏移或内封第 2 轨串台到新剧集
            activeSecondarySubId = null
            ready.mpv.setPropertyString("secondary-sid", "no")
            ready.mpv.setPropertyDouble("sub-delay", 0.0)
            ready.mpv.setPropertyDouble("audio-delay", 0.0)
            if (!orderedChaptersPlaylistPath.isNullOrBlank()) {
                ready.mpv.setPropertyString("ordered-chapters", "yes")
                ready.mpv.setPropertyString("ordered-chapters-files", orderedChaptersPlaylistPath)
                ready.mpv.setPropertyString("access-references", "yes")
            } else {
                ready.mpv.setPropertyString("ordered-chapters-files", "")
            }
            val isHttpStream = url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true)
            // HTTP/回环桥流开启 FFmpeg 短时断网自动重连续播，避免 Wi-Fi 漫游或 SMB/WebDAV 瞬断直接报错退出
            runCatching {
                ready.mpv.setPropertyString(
                    "stream-lavf-o",
                    if (isHttpStream) "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=4" else "",
                )
            }
            ready.mpv.setPropertyBoolean("pause", true)
            active.nativeDispatched = true
            ready.nativeFileSlots.onNativeLoadDispatched()
            ready.mpv.command(arrayOf("loadfile", url, "replace"))
        }.onFailure { err ->
            active.awaitingFileLoad = false
            finishPendingInitialStarts(active, false)
            loadReadyGate.publishError {
                val msg = err.message.orEmpty()
                val errMsg = androidContext?.localizedStringOrFallback(
                    R.string.player_err_mpv_load_failed,
                    "Load failed: $msg",
                    msg,
                ) ?: "Load failed: $msg"
                _state.update {
                    it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false)
                }
            }
        }
    }

    private fun destroyNativeOnActor() {
        val current = phase
        if (current is EnginePhase.Ready) {
            current.activeLoad?.let { finishPendingInitialStarts(it, false) }
            current.activeLoad = null
            activeNativeOwner = null
            runCatching { current.mpv.deactivateBridges() }
            if (nativeHasSurface) {
                runCatching { current.mpv.detachSurface() }
                nativeHasSurface = false
            }
            runCatching { current.mpv.destroy() }
        }
        surface = surface.copy(attached = false, appliedSize = null)
        _surfaceAttached.value = false
        hasUnconfirmedSeek = false
        if (phase !is EnginePhase.Released) {
            phase = EnginePhase.Idle
            phaseSnapshot = EnginePhaseSnapshot.IDLE
        }
    }

    // ==================== Surface Management ====================

    fun onSurfaceAvailable(newSurface: Any) {
        surface = surface.copy(current = newSurface, attached = false, appliedSize = null)
        val ready = phase as? EnginePhase.Ready ?: return
        attachSurfaceToMpv(ready.mpv, newSurface)
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surface = surface.copy(latestSize = SurfaceSize(width, height))
        val ready = phase as? EnginePhase.Ready ?: return
        applyPendingSurfaceSize(ready.mpv)
    }

    /**
     * 经 actor 线程收敛 Surface 销毁：先暂停播放降低渲染竞态，
     * 仅对 `vo=gpu`（COMPAT_SW）安全解绑 Surface 防 HDMI/退后台 `EGL_BAD_SURFACE`；
     * 对 `vo=gpu-next`（DV5_TONEMAP）继续保留护栏不主动 `detachSurface()`，防前台恢复黑屏。
     */
    fun onSurfaceDestroyed() {
        val ready = phase as? EnginePhase.Ready
        if (ready != null) {
            if (!_state.value.paused) {
                runCatching { ready.mpv.setPropertyBoolean("pause", true) }
            }
            if (ready.profile != MpvLaunchProfile.DV5_TONEMAP && nativeHasSurface) {
                runCatching { ready.mpv.detachSurface() }
                nativeHasSurface = false
            }
        }
        surface = surface.copy(current = null, attached = false, appliedSize = null)
        _surfaceAttached.value = false
    }

    private fun attachSurfaceToMpv(mpv: NativeMpv, target: Any) {
        runCatching {
            mpv.attachSurface(target)
            nativeHasSurface = true
            surface = surface.copy(attached = true)
            applyPendingSurfaceSize(mpv)
            _surfaceAttached.value = true
        }.onFailure { logActorError("attachSurface", it) }
    }

    private fun applyPendingSurfaceSize(mpv: NativeMpv) {
        val pending = surface.pendingSize ?: return
        runCatching {
            mpv.setPropertyString("android-surface-size", "${pending.width}x${pending.height}")
            surface = surface.copy(appliedSize = pending)
        }.onFailure { logActorError("surfaceSize", it) }
    }

    // ==================== Playback Controls ====================

    fun playOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.desiredPaused = false
        if (_state.value.eof) {
            runCatching { ready.mpv.command(arrayOf("seek", "0", "absolute")) }
            _state.update { it.copy(eof = false) }
        }
        runCatching { ready.mpv.setPropertyBoolean("pause", false) }
    }

    fun pauseOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.desiredPaused = true
        runCatching { ready.mpv.setPropertyBoolean("pause", true) }
    }

    fun seekOnActor(positionMs: Long, exact: Boolean = true) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        val secStr = "%.3f".format(java.util.Locale.US, clamped / 1000.0)
        val mode = if (exact) "absolute+exact" else "absolute+keyframes"
        ready.activeLoad?.unconfirmedSeekMs = clamped
        hasUnconfirmedSeek = true
        _position.value = clamped
        if (_state.value.eof) {
            _state.update { it.copy(eof = false) }
        }
        runCatching { ready.mpv.command(arrayOf("seek", secStr, mode)) }
    }

    private fun handleStartPlaybackAt(cmd: EngineCmd.User.StartPlaybackAt) {
        val ready = phase as? EnginePhase.Ready
        val active = ready?.activeLoad
        if (ready == null || active == null) {
            cmd.completion.complete(false)
            return
        }
        if (active.awaitingFileLoad) {
            active.pendingInitialStarts += PendingInitialStart(cmd.positionMs, cmd.autoUnpause, cmd.completion)
            return
        }
        applyInitialStartNow(ready, active, cmd.positionMs, cmd.autoUnpause)
        cmd.completion.complete(true)
    }

    private fun applyInitialStartNow(
        ready: EnginePhase.Ready,
        active: ActiveLoad,
        positionMs: Long?,
        autoUnpause: Boolean,
    ) {
        if (positionMs != null && positionMs > 0L) {
            seekOnActor(positionMs, exact = true)
        }
        active.desiredPaused = !autoUnpause
        runCatching { ready.mpv.setPropertyBoolean("pause", !autoUnpause) }
    }

    private fun finishPendingInitialStarts(active: ActiveLoad, result: Boolean) {
        val list = active.pendingInitialStarts.toList()
        active.pendingInitialStarts.clear()
        list.forEach { it.completion.complete(result) }
    }

    fun setVolumeOnActor(volume: Int) {
        val clamped = volume.coerceIn(0, 200)
        desiredVolume = clamped
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyDouble("volume", clamped.toDouble()) }
    }

    fun setMutedOnActor(muted: Boolean) {
        desiredMuted = muted
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyBoolean("mute", muted) }
    }

    fun setNightAudioDrcOnActor(enabled: Boolean) {
        nightDrcActive = enabled
        val ready = phase as? EnginePhase.Ready ?: return
        rebuildAudioFiltersOnActor(ready.mpv, ready.config)
    }

    /** 倍速 `!= 1.0x` 才动态挂载 `scaletempo2`，默认 `1.0x` 卸下滤镜节省 32 位电视 CPU；与夜间 DRC 统一编排。 */
    fun setRateOnActor(rate: Float) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = rate.coerceIn(0.25f, 8.0f)
        val needFilter = kotlin.math.abs(clamped - 1.0f) > 0.01f
        if (needFilter != scaletempoActive) {
            scaletempoActive = needFilter
            rebuildAudioFiltersOnActor(ready.mpv, ready.config)
        }
        runCatching { ready.mpv.setPropertyDouble("speed", clamped.toDouble()) }
    }

    private fun rebuildAudioFiltersOnActor(mpv: NativeMpv, config: PlayerConfig) {
        val filters = buildList {
            if (scaletempoActive) {
                add("scaletempo2=min-speed=${config.minSpeed}:max-speed=${config.maxSpeed}")
            }
            if (nightDrcActive) {
                add("lavfi=[dynaudnorm=f=150:g=15:p=0.9:m=5.0]")
            }
        }.joinToString(",")
        runCatching { mpv.setPropertyString("af", filters) }
    }

    fun setAudioTrackOnActor(id: Int) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyString("aid", if (id <= 0) "no" else id.toString()) }
        refreshTracksOnActor(ready.mpv)
    }

    fun setSubtitleTrackOnActor(id: Int) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyString("sid", if (id <= 0) "no" else id.toString()) }
        refreshTracksOnActor(ready.mpv)
    }

    fun setVideoTrackOnActor(id: Int) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyString("vid", if (id <= 0) "no" else id.toString()) }
        refreshTracksOnActor(ready.mpv)
    }

    fun addExternalAudioOnActor(pathOrUrl: String, title: String?, select: Boolean) {
        val ready = phase as? EnginePhase.Ready ?: return
        val mode = if (select) "select" else "auto"
        val args = if (!title.isNullOrBlank()) {
            arrayOf("audio-add", pathOrUrl, mode, title)
        } else {
            arrayOf("audio-add", pathOrUrl, mode)
        }
        runCatching { ready.mpv.command(args) }
    }

    fun addExternalSubtitleOnActor(pathOrUrl: String, title: String?, select: Boolean = true) {
        val ready = phase as? EnginePhase.Ready ?: return
        val mode = if (select) "select" else "auto"
        val args = if (!title.isNullOrBlank()) {
            arrayOf("sub-add", pathOrUrl, mode, title)
        } else {
            arrayOf("sub-add", pathOrUrl, mode)
        }
        runCatching { ready.mpv.command(args) }
        refreshTracksOnActor(ready.mpv)
    }

    /**
     * 原生设置或清除副字幕（`sub-add <path> auto` + `secondary-sid` + `secondary-sub-pos`）：
     * 替换时先 `sub-remove` 旧外挂副字幕轨，避免 track-list 无限膨胀；
     * `secondary-sub-ass-override` 按能力 `runCatching` 防旧版 libmpv 报错。
     */
    fun setSecondarySubtitleOnActor(pathOrUrl: String?, title: String?) {
        val ready = phase as? EnginePhase.Ready ?: return
        val mpv = ready.mpv
        activeSecondarySubId?.let { prevId ->
            runCatching { mpv.setPropertyString("secondary-sid", "no") }
            runCatching { mpv.command(arrayOf("sub-remove", prevId.toString())) }
            activeSecondarySubId = null
        }
        if (pathOrUrl.isNullOrBlank()) {
            runCatching { mpv.setPropertyString("secondary-sid", "no") }
            refreshTracksOnActor(mpv)
            return
        }
        val existingSubIds = collectSubTrackIdsOnActor(mpv)
        val args = if (!title.isNullOrBlank()) {
            arrayOf("sub-add", pathOrUrl, "auto", title)
        } else {
            arrayOf("sub-add", pathOrUrl, "auto")
        }
        runCatching { mpv.command(args) }
        val updatedSubIds = collectSubTrackIdsOnActor(mpv)
        val newSubId = updatedSubIds.lastOrNull { it !in existingSubIds } ?: updatedSubIds.lastOrNull()
        if (newSubId != null) {
            activeSecondarySubId = newSubId
            runCatching { mpv.setPropertyString("secondary-sid", newSubId.toString()) }
            runCatching {
                mpv.setPropertyString("secondary-sub-pos", lastSubtitleStyle.secondaryPosition.coerceIn(0, 100).toString())
            }
            runCatching { mpv.setPropertyString("secondary-sub-ass-override", "force") }
        }
        refreshTracksOnActor(mpv)
    }

    private fun collectSubTrackIdsOnActor(mpv: NativeMpv): List<Int> {
        val count = runCatching { mpv.getPropertyInt("track-list/count") }.getOrNull() ?: return emptyList()
        val ids = ArrayList<Int>()
        for (i in 0 until count.coerceAtMost(128)) {
            if (runCatching { mpv.getPropertyString("track-list/$i/type") }.getOrNull() == "sub") {
                runCatching { mpv.getPropertyInt("track-list/$i/id") }.getOrNull()?.let { ids += it }
            }
        }
        return ids
    }

    fun applySubtitleStyleOnActor(style: SubtitleStyleConfig) {
        lastSubtitleStyle = style
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching {
            if (style.font.isNotBlank()) ready.mpv.setPropertyString("sub-font", style.font)
            if (!style.fontDir.isNullOrBlank()) ready.mpv.setPropertyString("sub-fonts-dir", style.fontDir)
            ready.mpv.setPropertyString("sub-scale", style.scale.toString())
            ready.mpv.setPropertyString("sub-color", style.color)
            ready.mpv.setPropertyString("sub-border-size", style.borderSize.toString())
            ready.mpv.setPropertyBoolean("sub-bold", style.bold)
            ready.mpv.setPropertyString("sub-ass-override", style.styleOverride)
            ready.mpv.setPropertyString("sub-pos", style.position.coerceIn(0, 100).toString())
            ready.mpv.setPropertyString("secondary-sub-pos", style.secondaryPosition.coerceIn(0, 100).toString())
        }
        runCatching {
            ready.mpv.setPropertyString("sub-border-style", if (style.backgroundBox) "opaque-box" else "outline-and-shadow")
        }
        runCatching {
            ready.mpv.setPropertyString("sub-back-color", if (style.backgroundBox) "#99000000" else "#00000000")
        }
        applyHdrSubtitleDimmingOnActor(ready.mpv, _mediaInfo.value?.hdrInfo?.isHDR == true, style)
    }

    /**
     * HDR 字幕亮度压暗（兼容 ASS / PGS / SRT）：
     * 优先使用 mpv 现代 `sub-hdr-peak`（以 ITU-R BT.2408 203 nits 漫反射白为 100% 基准缩放），
     * 若当前构建不支持 `sub-hdr-peak` 则回退缩放 `sub-color`。
     */
    private fun applyHdrSubtitleDimmingOnActor(
        mpv: NativeMpv,
        isHdr: Boolean,
        style: SubtitleStyleConfig,
    ) {
        val brightness = style.hdrBrightness.coerceIn(0.4f, 1.0f)
        if (!isHdr) {
            runCatching { mpv.setPropertyString("sub-hdr-peak", "auto") }
            runCatching { mpv.setPropertyString("sub-color", style.color) }
            runCatching { mpv.setPropertyString("sub-border-color", "#FF000000") }
            return
        }
        val peakNits = (brightness * 203.0).roundToInt().coerceIn(80, 203)
        runCatching { mpv.setPropertyString("sub-hdr-peak", peakNits.toString()) }
        val supported = runCatching { mpv.getPropertyString("sub-hdr-peak") }.getOrNull() != null
        if (!supported) {
            runCatching { mpv.setPropertyString("sub-color", scaleHexColorLuminance(style.color, brightness)) }
        }
    }

    fun setSubDelayMsOnActor(delayMs: Long) {
        val ready = phase as? EnginePhase.Ready ?: return
        val sec = delayMs / 1000.0
        ready.activeLoad?.subDelaySec = sec
        runCatching { ready.mpv.setPropertyDouble("sub-delay", sec) }
    }

    fun setAudioDelayMsOnActor(delayMs: Long) {
        val ready = phase as? EnginePhase.Ready ?: return
        val sec = delayMs / 1000.0
        ready.activeLoad?.audioDelaySec = sec
        runCatching { ready.mpv.setPropertyDouble("audio-delay", sec) }
    }

    fun setVideoAspectModeOnActor(mode: VideoAspectMode) {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.videoAspectMode = mode
        runCatching {
            ready.mpv.setPropertyString("video-zoom", "0.000")
            when (mode) {
                VideoAspectMode.FIT -> {
                    ready.mpv.setPropertyString("keepaspect", "yes")
                    ready.mpv.setPropertyString("panscan", "0")
                    ready.mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.FILL -> {
                    ready.mpv.setPropertyString("keepaspect", "yes")
                    ready.mpv.setPropertyString("panscan", "1")
                    ready.mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.STRETCH -> {
                    ready.mpv.setPropertyString("keepaspect", "no")
                    ready.mpv.setPropertyString("panscan", "0")
                    ready.mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.RATIO_16_9 -> {
                    ready.mpv.setPropertyString("keepaspect", "yes")
                    ready.mpv.setPropertyString("panscan", "0")
                    ready.mpv.setPropertyString("video-aspect-override", "16:9")
                }
                VideoAspectMode.RATIO_4_3 -> {
                    ready.mpv.setPropertyString("keepaspect", "yes")
                    ready.mpv.setPropertyString("panscan", "0")
                    ready.mpv.setPropertyString("video-aspect-override", "4:3")
                }
            }
        }
    }

    fun setVideoZoomOnActor(zoomFactor: Float) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = zoomFactor.coerceIn(0.5f, 3.0f)
        val log2Zoom = (ln(clamped.toDouble()) / ln(2.0))
        val formatted = "%.3f".format(java.util.Locale.US, log2Zoom)
        ready.activeLoad?.videoZoom = formatted
        runCatching { ready.mpv.setPropertyString("video-zoom", formatted) }
    }

    private fun readLiveStatsOnActor(): LivePlaybackStats {
        val ready = phase as? EnginePhase.Ready ?: return LivePlaybackStats()
        val mpv = ready.mpv
        return LivePlaybackStats(
            fps = runCatching { mpv.getPropertyDouble("estimated-vf-fps") }.getOrNull(),
            droppedFrames = runCatching { mpv.getPropertyInt("frame-drop-count") }.getOrNull(),
            avSyncMs = runCatching { mpv.getPropertyDouble("avsync")?.times(1000.0) }.getOrNull(),
            cacheSeconds = runCatching { mpv.getPropertyDouble("demuxer-cache-duration") }.getOrNull(),
            cacheUsedBytes = runCatching { mpv.getPropertyInt("demuxer-cache-state/fw-bytes")?.toLong() }.getOrNull(),
        )
    }

    // ==================== Native Event Handling ====================

    private fun handleNativeCmd(cmd: EngineCmd.Native) {
        val ready = phase as? EnginePhase.Ready ?: return
        if (cmd.owner !== ready.mpv) return

        when (cmd) {
            is EngineCmd.Native.Event -> handleMpvEvent(ready, cmd.eventId)
            is EngineCmd.Native.EndFile -> handleMpvEndFile(ready, cmd.reason, cmd.error)
            is EngineCmd.Native.Property -> handleMpvProperty(ready, cmd.name, cmd.value)
            is EngineCmd.Native.ErrorLog -> {
                val active = ready.activeLoad ?: return
                val err = extractMpvLoadLogError(
                    prefix = cmd.prefix,
                    level = cmd.level,
                    errorThresholdLevel = MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR,
                    text = cmd.text,
                    awaitingFileLoad = active.awaitingFileLoad,
                    replacingFile = ready.nativeFileSlots.isReplacingActive,
                )
                if (err != null) active.recentMpvLoadError = err
            }
            is EngineCmd.Native.PositionConfirmed -> {
                hasUnconfirmedSeek = false
                ready.activeLoad?.unconfirmedSeekMs = null
                _position.value = cmd.positionMs.coerceAtLeast(0L)
            }
        }
    }

    private fun handleMpvEvent(ready: EnginePhase.Ready, eventId: Int) {
        val active = ready.activeLoad
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                ready.nativeFileSlots.onFileLoaded()
                if (active != null) {
                    active.awaitingFileLoad = false
                    for (extAudio in active.pendingExternalAudios) {
                        addExternalAudioOnActor(extAudio.pathOrUrl, extAudio.title, extAudio.select)
                    }
                    refreshMediaInfoOnActor(ready)
                    refreshTracksOnActor(ready.mpv)
                    refreshChaptersOnActor(ready.mpv)
                    loadReadyGate.tryPublishReady {
                        _state.update {
                            it.copy(
                                status = if (it.paused) PlaybackStatus.READY else PlaybackStatus.PLAYING,
                                buffering = false,
                                eof = false,
                                error = null,
                            )
                        }
                    }
                    val starts = active.pendingInitialStarts.toList()
                    active.pendingInitialStarts.clear()
                    starts.forEach { p ->
                        applyInitialStartNow(ready, active, p.positionMs, p.autoUnpause)
                        p.completion.complete(true)
                    }
                }
            }
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> {
                hasUnconfirmedSeek = true
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                hasUnconfirmedSeek = false
                active?.unconfirmedSeekMs = null
                refreshMediaInfoOnActor(ready)
            }
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                refreshMediaInfoOnActor(ready)
            }
        }
    }

    private fun handleMpvEndFile(ready: EnginePhase.Ready, reason: Int, error: Int) {
        // 1. 播放列表/重定向由 mpv 自动切向下一条目，绝不可扣减 nativeFileSlots 槽位计数
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_REDIRECT) {
            return
        }
        // 2. 吸收换源/切集主动替换触发的旧文件结束事件
        val wasReplaced = ready.nativeFileSlots.onEndFile()
        if (wasReplaced) return

        val active = ready.activeLoad
        // 2b. 若新集处于 prepareAsyncLoad() 占位期尚未向 native 派发 loadfile，此时到达的 END_FILE 必属上一集残余关闭，直接吸收不污染新集 loadReadyGate
        if (active != null && !active.nativeDispatched) {
            return
        }
        // 3. 显式停止/退出：不误报错误或播完，但若仍在等待首帧启动必须解除挂起
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP ||
            reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_QUIT
        ) {
            if (active != null && active.awaitingFileLoad) {
                active.awaitingFileLoad = false
                finishPendingInitialStarts(active, false)
            }
            return
        }

        // 4. 结构化错误回调（即使 requestLogMessages("no") 静默也能准确报告原因）
        val isStructuredError = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR || error < 0
        val err = if (isStructuredError) {
            active?.recentMpvLoadError?.trim()?.takeIf { it.isNotEmpty() }
                ?: describeMpvErrorCode(error, androidContext)
        } else {
            resolveMpvEndFileError(
                recentLoadError = active?.recentMpvLoadError,
                awaitingFileLoad = active?.awaitingFileLoad == true,
                replacingFile = false,
                released = released,
                context = androidContext,
            )
        }

        if (err != null) {
            if (active != null) {
                active.awaitingFileLoad = false
                finishPendingInitialStarts(active, false)
            }
            loadReadyGate.publishError {
                _state.update {
                    it.copy(status = PlaybackStatus.ERROR, error = err, paused = true, buffering = false)
                }
            }
        } else if (loadReadyGate.shouldPublishTerminalEvent()) {
            _state.update { it.copy(status = PlaybackStatus.ENDED, eof = true, paused = true, buffering = false) }
        }
    }

    private fun handleMpvProperty(ready: EnginePhase.Ready, name: String, value: Any?) {
        when (name) {
            "pause" -> {
                val paused = value as? Boolean ?: return
                _state.update { cur ->
                    val nextStatus = when {
                        cur.status == PlaybackStatus.ERROR -> cur.status
                        cur.status == PlaybackStatus.ENDED -> if (!paused) PlaybackStatus.PLAYING else PlaybackStatus.ENDED
                        ready.activeLoad?.awaitingFileLoad == true -> PlaybackStatus.LOADING
                        paused -> if (cur.status == PlaybackStatus.READY) PlaybackStatus.READY else PlaybackStatus.PAUSED
                        else -> PlaybackStatus.PLAYING
                    }
                    val nextEof = if (cur.status == PlaybackStatus.ENDED && !paused) false else cur.eof
                    cur.copy(status = nextStatus, paused = paused, eof = nextEof)
                }
            }
            "eof-reached" -> {
                val eof = value as? Boolean ?: return
                if (eof) {
                    _state.update { it.copy(status = PlaybackStatus.ENDED, eof = true, paused = true, buffering = false) }
                } else {
                    _state.update { cur ->
                        if (cur.eof || cur.status == PlaybackStatus.ENDED) {
                            val restored = when {
                                cur.status == PlaybackStatus.ERROR -> cur.status
                                ready.activeLoad?.awaitingFileLoad == true -> PlaybackStatus.LOADING
                                cur.paused -> PlaybackStatus.PAUSED
                                else -> PlaybackStatus.PLAYING
                            }
                            cur.copy(status = restored, eof = false)
                        } else {
                            cur
                        }
                    }
                }
            }
            "paused-for-cache" -> {
                val buf = value as? Boolean ?: return
                _state.update { it.copy(buffering = buf) }
            }
            "duration" -> {
                val sec = (value as? Number)?.toDouble() ?: return
                if (sec > 0.0) {
                    _state.update { it.copy(durationMs = (sec * 1000.0).toLong()) }
                }
            }
            "speed" -> {
                val spd = (value as? Number)?.toFloat() ?: return
                _state.update { it.copy(rate = spd) }
            }
            "volume" -> {
                val vol = (value as? Number)?.toInt() ?: return
                _state.update { it.copy(volume = vol) }
            }
            "mute" -> {
                val muted = value as? Boolean ?: return
                _state.update { it.copy(muted = muted) }
            }
            "track-list/count" -> refreshTracksOnActor(ready.mpv)
            "chapter-list/count" -> refreshChaptersOnActor(ready.mpv)
            "hwdec-current", "video-params/w", "video-params/h" -> refreshMediaInfoOnActor(ready)
        }
    }

    private fun refreshMediaInfoOnActor(ready: EnginePhase.Ready) {
        val mpv = ready.mpv
        val w = runCatching { mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyInt("video-params/h") }.getOrNull() ?: 0
        val fps = runCatching { mpv.getPropertyDouble("container-fps") ?: mpv.getPropertyDouble("estimated-vf-fps") }.getOrNull() ?: 0.0
        val dur = runCatching { mpv.getPropertyDouble("duration")?.times(1000.0)?.toLong() }.getOrNull() ?: _state.value.durationMs
        val hwdec = runCatching { mpv.getPropertyString("hwdec-current") }.getOrNull()
        val vCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull()
        val aCodec = runCatching { mpv.getPropertyString("audio-codec-name") }.getOrNull()
        val gamma = runCatching { mpv.getPropertyString("video-params/gamma") }.getOrNull()
        val primaries = runCatching { mpv.getPropertyString("video-params/primaries") }.getOrNull()
        val colormatrix = runCatching { mpv.getPropertyString("video-params/colormatrix") }.getOrNull()
        val rotation = runCatching { mpv.getPropertyInt("video-params/rotate") }.getOrNull() ?: 0
        val sar = runCatching { mpv.getPropertyDouble("video-params/par")?.toFloat() }.getOrNull() ?: 1.0f

        val hdr = resolveUpdatedHdrInfo(
            gamma = gamma,
            primaries = primaries,
            maxCll = 0.0,
            existing = _mediaInfo.value?.hdrInfo,
            colormatrix = colormatrix,
        )
        val voName = if (ready.profile == MpvLaunchProfile.DV5_TONEMAP) "gpu-next" else "gpu"
        val isHw = !hwdec.isNullOrBlank() && hwdec != "no"

        val audioFmt = runCatching { mpv.getPropertyString("audio-params/format") }.getOrNull().orEmpty()
        val isSpdif = audioFmt.startsWith("spdif", ignoreCase = true)

        _mediaInfo.value = MediaInfo(
            title = runCatching { mpv.getPropertyString("media-title") }.getOrNull(),
            filePath = ready.activeLoad?.url,
            containerFormat = runCatching { mpv.getPropertyString("file-format") }.getOrNull(),
            videoCodec = vCodec,
            audioCodec = aCodec,
            width = w,
            height = h,
            fps = fps,
            videoBitrate = runCatching { mpv.getPropertyDouble("video-bitrate")?.toInt() }.getOrNull() ?: 0,
            audioBitrate = runCatching { mpv.getPropertyDouble("audio-bitrate")?.toInt() }.getOrNull() ?: 0,
            audioSampleRate = runCatching { mpv.getPropertyInt("audio-params/samplerate") }.getOrNull() ?: 0,
            audioChannels = runCatching { mpv.getPropertyInt("audio-params/channel-count") }.getOrNull() ?: 0,
            durationMs = dur,
            hdrInfo = hdr,
            hwdecCurrent = hwdec,
            requestedHwdec = ready.config.hwdec,
            vo = voName,
            gpuApi = "opengl",
            rotation = rotation,
            pixelWidthHeightRatio = sar,
            engineKind = PlaybackEngineKind.MPV,
            decoderName = if (isHw) "mpv-$hwdec" else "mpv-sw ($vCodec)",
            isHardwareDecoded = isHw,
            audioPassthroughActive = isSpdif,
        )
        applyHdrSubtitleDimmingOnActor(mpv, hdr?.isHDR == true, lastSubtitleStyle)
        if (PlaybackDiagLog.isEnabled() && w > 0 && h > 0) {
            val hdrLabel = when {
                hdr?.colormatrix.equals("dolbyvision", ignoreCase = true) -> "dv5"
                hdr?.gamma == "pq" -> "hdr10"
                hdr?.gamma == "hlg" -> "hlg"
                else -> "sdr"
            }
            val diagKey = "$voName|$hwdec|$vCodec|$aCodec|$w|$h|$hdrLabel"
            if (diagKey != lastDiagDecoderKey) {
                lastDiagDecoderKey = diagKey
                PlaybackDiagLog.decoder(
                    engine = PlaybackEngineKind.MPV,
                    videoCodec = vCodec,
                    videoDecoder = if (isHw) "mpv-$hwdec" else "mpv-sw",
                    isHw = isHw,
                    audioMode = "mpv_pcm",
                    audioCodec = aCodec,
                    width = w,
                    height = h,
                    fps = fps,
                    hdr = hdrLabel,
                )
            }
        }
    }

    private fun refreshTracksOnActor(mpv: NativeMpv) {
        val count = runCatching { mpv.getPropertyInt("track-list/count") }.getOrNull() ?: return
        val primarySid = runCatching { mpv.getPropertyInt("sid") }.getOrNull()
        val secondaryId = activeSecondarySubId
        val videos = mutableListOf<TrackInfo>()
        val audios = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        for (i in 0 until count.coerceAtMost(128)) {
            val typeStr = runCatching { mpv.getPropertyString("track-list/$i/type") }.getOrNull() ?: continue
            val id = runCatching { mpv.getPropertyInt("track-list/$i/id") }.getOrNull() ?: continue
            if (typeStr == "sub" && secondaryId != null && id == secondaryId) continue
            val title = runCatching { mpv.getPropertyString("track-list/$i/title") }.getOrNull()
            val lang = runCatching { mpv.getPropertyString("track-list/$i/lang") }.getOrNull()
            val codec = runCatching { mpv.getPropertyString("track-list/$i/codec") }.getOrNull()
            val external = runCatching { mpv.getPropertyBoolean("track-list/$i/external") }.getOrNull() == true
            val rawSelected = runCatching { mpv.getPropertyBoolean("track-list/$i/selected") }.getOrNull() == true
            val selected = if (typeStr == "sub" && primarySid != null) (id == primarySid) else rawSelected
            when (typeStr) {
                "video" -> videos += TrackInfo(id, TrackType.VIDEO, title, lang, codec, external, selected)
                "audio" -> audios += TrackInfo(id, TrackType.AUDIO, title, lang, codec, external, selected)
                "sub" -> subs += TrackInfo(id, TrackType.SUBTITLE, title, lang, codec, external, selected)
            }
        }
        _tracks.value = TrackList(video = videos, audio = audios, subtitle = subs)
    }

    private fun refreshChaptersOnActor(mpv: NativeMpv) {
        val count = runCatching { mpv.getPropertyInt("chapter-list/count") }.getOrNull() ?: return
        val list = ArrayList<ChapterInfo>(count.coerceAtMost(256))
        for (i in 0 until count.coerceAtMost(256)) {
            val chapterNumber = i + 1
            val title = runCatching { mpv.getPropertyString("chapter-list/$i/title") }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: androidContext?.localizedStringOrFallback(
                    R.string.player_chapter_default,
                    "Chapter $chapterNumber",
                    chapterNumber,
                )
                ?: "Chapter $chapterNumber"
            val timeSec = runCatching { mpv.getPropertyDouble("chapter-list/$i/time") }.getOrNull() ?: 0.0
            list += ChapterInfo(index = i, title = title, timeMs = (timeSec * 1000.0).toLong().coerceAtLeast(0L))
        }
        _chapters.value = list
    }

    private fun logActorError(where: String, err: Throwable) {
        logger?.appEvent("MpvActor", "$where failed: ${err.message}", LogLevel.WARN)
    }

    companion object {
        private val nextActorId = AtomicLong(0L)

        internal fun scaleHexColorLuminance(hex: String, factor: Float): String {
            val clean = hex.trim().removePrefix("#")
            val (a, r, g, b) = when (clean.length) {
                8 -> listOf(
                    clean.substring(0, 2).toIntOrNull(16) ?: 255,
                    clean.substring(2, 4).toIntOrNull(16) ?: 255,
                    clean.substring(4, 6).toIntOrNull(16) ?: 255,
                    clean.substring(6, 8).toIntOrNull(16) ?: 255,
                )
                6 -> listOf(
                    255,
                    clean.substring(0, 2).toIntOrNull(16) ?: 255,
                    clean.substring(2, 4).toIntOrNull(16) ?: 255,
                    clean.substring(4, 6).toIntOrNull(16) ?: 255,
                )
                else -> listOf(255, 255, 255, 255)
            }
            val f = factor.coerceIn(0.4f, 1.0f)
            val sr = (r * f).roundToInt().coerceIn(0, 255)
            val sg = (g * f).roundToInt().coerceIn(0, 255)
            val sb = (b * f).roundToInt().coerceIn(0, 255)
            return "#%02X%02X%02X%02X".format(a, sr, sg, sb)
        }
    }
}

/** Maps libmpv 1.1.0 `eventEndFile` negative error codes to localized user-facing messages. */
internal fun describeMpvErrorCode(error: Int, context: Context? = null): String = when (error) {
    MPVLib.MpvError.MPV_ERROR_LOADING_FAILED -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_loading_failed,
        "Failed to open or demux media",
    ) ?: "Failed to open or demux media"
    MPVLib.MpvError.MPV_ERROR_AO_INIT_FAILED -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_ao_init,
        "Audio output initialization failed",
    ) ?: "Audio output initialization failed"
    MPVLib.MpvError.MPV_ERROR_VO_INIT_FAILED -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_vo_init,
        "Video renderer initialization failed",
    ) ?: "Video renderer initialization failed"
    MPVLib.MpvError.MPV_ERROR_NOTHING_TO_PLAY -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_nothing,
        "No playable audio or video streams found",
    ) ?: "No playable audio or video streams found"
    MPVLib.MpvError.MPV_ERROR_UNKNOWN_FORMAT -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_unknown_format,
        "Unrecognized media format",
    ) ?: "Unrecognized media format"
    MPVLib.MpvError.MPV_ERROR_UNSUPPORTED -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_unsupported,
        "Current media format is not supported",
    ) ?: "Current media format is not supported"
    MPVLib.MpvError.MPV_ERROR_NOMEM -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_nomem,
        "Out of memory; unable to continue playback",
    ) ?: "Out of memory; unable to continue playback"
    MPVLib.MpvError.MPV_ERROR_GENERIC -> context?.localizedStringOrFallback(
        R.string.player_err_mpv_code_generic,
        "Compatibility engine playback failed",
    ) ?: "Compatibility engine playback failed"
    else -> if (error < 0) {
        context?.localizedStringOrFallback(
            R.string.player_err_mpv_code_generic_with_code,
            "Compatibility engine playback failed (code=$error)",
            error,
        ) ?: "Compatibility engine playback failed (code=$error)"
    } else {
        context?.localizedStringOrFallback(
            R.string.player_err_mpv_code_open_failed,
            "Failed to open media",
        ) ?: "Failed to open media"
    }
}
