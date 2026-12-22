package io.github.beingnoability.uvuplayer.core.player

import dev.jdtech.mpv.MPVLib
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

internal data class ActiveLoad(
    val loadId: Long,
    val url: String,
    var awaitingFileLoad: Boolean = true,
    var recentMpvLoadError: String? = null,
    var subDelaySec: Double = 0.0,
    var audioDelaySec: Double = 0.0,
    var videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    var videoZoom: String = "0.000",
    var desiredPaused: Boolean? = null,
    var unconfirmedSeekMs: Long? = null,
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
        add("cache-secs" to "${config.cacheSecs}")

        val effectiveHwdec = resolveEffectiveHwdec(config.hwdec, profile)
        add("hwdec" to effectiveHwdec)
        add("ao" to config.audioOutput)
        add("target-colorspace-hint" to "no")
        add("tone-mapping" to "auto")
        add("hdr-compute-peak" to "auto")
        add("sub-auto" to config.subAuto)
        add("sub-codepage" to config.subCodepage)
        appendSubtitleStyleStringProperties(this, config, previousConfig = null)
    }

    internal fun resolveEffectiveHwdec(requestedHwdec: String, profile: MpvLaunchProfile): String = when {
        // 实机实证：Android MediaCodec (`mediacodec-copy`) 剥离 DV Profile 5 NAL 62 RPU 侧数据，
        // 导致 libplacebo 无法重塑 IPTPQc2 而偏绿/紫；DV5_TONEMAP 固定走 FFmpeg 软解保留完整 RPU 交给 gpu-next MMR 重塑。
        profile == MpvLaunchProfile.DV5_TONEMAP -> "no"
        requestedHwdec == "no" -> "no"
        requestedHwdec == "mediacodec-copy" -> "mediacodec-copy"
        requestedHwdec == "mediacodec" -> "mediacodec"
        else -> "mediacodec" // auto-copy / auto 在瘦身 COMPAT_SW 下默认零拷贝 mediacodec（低端 32 位电视免拷回内存）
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
        if (previousConfig == null || previousConfig.cacheSize != config.cacheSize) {
            val effectiveCacheMb = if (isConstrainedMemory) config.cacheSize.coerceAtMost(24) else config.cacheSize
            add("demuxer-max-bytes" to "${effectiveCacheMb}MiB")
            add("demuxer-max-back-bytes" to "${(effectiveCacheMb / 2).coerceIn(8, 32)}MiB")
        }
        if (previousConfig == null || previousConfig.cacheSecs != config.cacheSecs) {
            add("cache-secs" to "${config.cacheSecs}")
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
        data class Destroy(val completion: CompletableDeferred<Unit>) : User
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
    ) {
        if (releaseRequested.get()) return
        postAction {
            if (loadId != loadIdCounter.get()) return@postAction
            loadOnActor(loadId, url, orderedChaptersPlaylistPath, profile)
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

    suspend fun destroyAndAwait() {
        if (releaseRequested.get()) {
            releaseDone.await()
            return
        }
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(EngineCmd.User.Destroy(done)).isSuccess) {
            done.await()
        }
    }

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
                    is EngineCmd.User.Destroy -> {
                        destroyNativeOnActor()
                        cmd.completion.complete(Unit)
                    }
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
            failInit("无法创建兼容内核: ${err.message}")
            return
        }
        if (mpv == null) {
            failInit("无法创建兼容内核 (MPVLib.create 返回 null)")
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
            scaletempoActive = false
            phaseSnapshot = EnginePhaseSnapshot.READY

            // Re-attach existing SurfaceSlot if SurfaceView arrived before init
            surface.current?.let { s ->
                attachSurfaceToMpv(mpv, s)
            }
        } catch (err: Throwable) {
            runCatching { mpv.deactivateBridges() }
            runCatching { mpv.destroy() }
            activeNativeOwner = null
            failInit("兼容内核初始化失败: ${err.message}")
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
        ready.config = config
    }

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
                _state.update { it.copy(status = PlaybackStatus.ERROR, error = "兼容内核尚未初始化", buffering = false) }
            }
            return
        }

        if (ready.activeLoad?.loadId != loadId) {
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
        }
        val active = ActiveLoad(loadId = loadId, url = url, pendingInitialStarts = preservedPendingStarts)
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
            // 切集清零原生字幕/音频延迟，防止上一集偏移静默串台到新剧集
            ready.mpv.setPropertyDouble("sub-delay", 0.0)
            ready.mpv.setPropertyDouble("audio-delay", 0.0)
            if (!orderedChaptersPlaylistPath.isNullOrBlank()) {
                ready.mpv.setPropertyString("ordered-chapters", "yes")
                ready.mpv.setPropertyString("ordered-chapters-files", orderedChaptersPlaylistPath)
                ready.mpv.setPropertyString("access-references", "yes")
            } else {
                ready.mpv.setPropertyString("ordered-chapters-files", "")
            }
            ready.mpv.setPropertyBoolean("pause", true)
            ready.nativeFileSlots.onNativeLoadDispatched()
            ready.mpv.command(arrayOf("loadfile", url, "replace"))
        }.onFailure { err ->
            loadReadyGate.publishError {
                _state.update {
                    it.copy(status = PlaybackStatus.ERROR, error = "加载失败: ${err.message}", buffering = false)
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
     * 护栏：切后台或旋转时 Android 销毁 SurfaceView，故意**不**调用 `MPVLib.detachSurface()`，
     * 避免 `vo=gpu-next` 在后台释放 EGL 后前台重新 attachSurface 时黑屏。
     */
    fun onSurfaceDestroyed() {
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
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyDouble("volume", volume.coerceIn(0, 100).toDouble()) }
    }

    fun setMutedOnActor(muted: Boolean) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyBoolean("mute", muted) }
    }

    /** 倍速 `!= 1.0x` 才动态挂载 `scaletempo2`，默认 `1.0x` 卸下滤镜节省 32 位电视 CPU。 */
    fun setRateOnActor(rate: Float) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = rate.coerceIn(0.25f, 8.0f)
        val needFilter = kotlin.math.abs(clamped - 1.0f) > 0.01f
        if (needFilter != scaletempoActive) {
            val afVal = if (needFilter) {
                "scaletempo2=min-speed=${ready.config.minSpeed}:max-speed=${ready.config.maxSpeed}"
            } else {
                ""
            }
            runCatching { ready.mpv.setPropertyString("af", afVal) }
            scaletempoActive = needFilter
        }
        runCatching { ready.mpv.setPropertyDouble("speed", clamped.toDouble()) }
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

    fun addExternalSubtitleOnActor(pathOrUrl: String, title: String?) {
        val ready = phase as? EnginePhase.Ready ?: return
        val args = if (!title.isNullOrBlank()) {
            arrayOf("sub-add", pathOrUrl, "select", title)
        } else {
            arrayOf("sub-add", pathOrUrl, "select")
        }
        runCatching { ready.mpv.command(args) }
    }

    fun applySubtitleStyleOnActor(style: SubtitleStyleConfig) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching {
            if (style.font.isNotBlank()) ready.mpv.setPropertyString("sub-font", style.font)
            if (!style.fontDir.isNullOrBlank()) ready.mpv.setPropertyString("sub-fonts-dir", style.fontDir)
            ready.mpv.setPropertyString("sub-scale", style.scale.toString())
            ready.mpv.setPropertyString("sub-color", style.color)
            ready.mpv.setPropertyString("sub-border-size", style.borderSize.toString())
            ready.mpv.setPropertyBoolean("sub-bold", style.bold)
            ready.mpv.setPropertyString("sub-ass-override", style.styleOverride)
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

    fun setPropertyStringOnActor(name: String, value: String) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyString(name, value) }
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
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                // 兼容旧单测或旧版事件路径；libmpv 1.1.0 实际独占走 eventEndFile(reason, error)
                handleMpvEndFile(
                    ready = ready,
                    reason = MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF,
                    error = 0,
                )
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
                ?: describeMpvErrorCode(error)
        } else {
            resolveMpvEndFileError(
                recentLoadError = active?.recentMpvLoadError,
                awaitingFileLoad = active?.awaitingFileLoad == true,
                replacingFile = false,
                released = released,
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
            audioPassthroughActive = false,
        )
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
        val videos = mutableListOf<TrackInfo>()
        val audios = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        for (i in 0 until count.coerceAtMost(128)) {
            val typeStr = runCatching { mpv.getPropertyString("track-list/$i/type") }.getOrNull() ?: continue
            val id = runCatching { mpv.getPropertyInt("track-list/$i/id") }.getOrNull() ?: continue
            val title = runCatching { mpv.getPropertyString("track-list/$i/title") }.getOrNull()
            val lang = runCatching { mpv.getPropertyString("track-list/$i/lang") }.getOrNull()
            val codec = runCatching { mpv.getPropertyString("track-list/$i/codec") }.getOrNull()
            val external = runCatching { mpv.getPropertyBoolean("track-list/$i/external") }.getOrNull() == true
            val selected = runCatching { mpv.getPropertyBoolean("track-list/$i/selected") }.getOrNull() == true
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
            val title = runCatching { mpv.getPropertyString("chapter-list/$i/title") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "章节 ${i + 1}"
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
    }
}

/** 将 libmpv 1.1.0 `eventEndFile` 负错误码映射为清晰可读的中文用户提示（严禁硬编码魔数）。 */
internal fun describeMpvErrorCode(error: Int): String = when (error) {
    MPVLib.MpvError.MPV_ERROR_LOADING_FAILED -> "媒体打开或解封装失败"
    MPVLib.MpvError.MPV_ERROR_AO_INIT_FAILED -> "音频输出初始化失败"
    MPVLib.MpvError.MPV_ERROR_VO_INIT_FAILED -> "视频渲染初始化失败"
    MPVLib.MpvError.MPV_ERROR_NOTHING_TO_PLAY -> "未找到可播放的音视频流"
    MPVLib.MpvError.MPV_ERROR_UNKNOWN_FORMAT -> "无法识别的媒体格式"
    MPVLib.MpvError.MPV_ERROR_UNSUPPORTED -> "当前媒体格式不受支持"
    MPVLib.MpvError.MPV_ERROR_NOMEM -> "内存不足，无法继续播放"
    MPVLib.MpvError.MPV_ERROR_GENERIC -> "兼容内核播放失败"
    else -> if (error < 0) "兼容内核播放失败 (code=$error)" else "媒体打开失败"
}
