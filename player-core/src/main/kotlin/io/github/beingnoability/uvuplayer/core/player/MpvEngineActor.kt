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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 可测原生 mpv 句柄抽象（生产实现包装 libmpv-android [MPVLib]，JVM 契约测试可注入模拟实现）。 */
internal interface NativeMpv {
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
    fun onNativeProperty(owner: NativeMpv, name: String, value: Any?)
    fun onFastTimePos(owner: NativeMpv, positionMs: Long)
    fun onNativeErrorLog(owner: NativeMpv, prefix: String, level: Int, text: String)
}

internal data class SurfaceSize(val width: Int, val height: Int)

/** Actor 顶层可变槽（跨 Idle / Ready / Failed / HDR Reinit 持久保活，防冷启与重试黑屏）。 */
internal data class SurfaceSlot(
    val current: Any? = null,
    val attached: Boolean = false,
    val latestSize: SurfaceSize? = null,
    val appliedSize: SurfaceSize? = null,
    val generation: Long = 0L,
) {
    val pendingSize: SurfaceSize?
        get() = if (current != null && attached) latestSize?.takeIf { it != appliedSize } else null
}

internal sealed interface EnginePhase {
    data object Idle : EnginePhase
    data class Ready(
        val mpv: NativeMpv,
        val backend: RenderBackend,
        var config: PlayerConfig,
        val nativeFileSlots: MpvNativeFileReplaceTracker = MpvNativeFileReplaceTracker(),
        var activeLoad: ActiveLoad? = null,
    ) : EnginePhase
    data class Failed(val message: String) : EnginePhase
    data object Released : EnginePhase
}

internal enum class EnginePhaseSnapshot { IDLE, INITIALIZING, READY, REINITING, FAILED, RELEASED }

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
    var recentMpvVoError: String? = null,
    var deferredRestoreForVulkanWatchdog: Boolean = false,
    var autoSwdecForDvProfile5: Boolean = false,
    var userOverrodeHwdecForLoad: Boolean = false,
    var subDelaySec: Double = 0.0,
    var videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    var videoZoom: String = "0.000",
    var reinitDone: Boolean = false,
    var reinitEpoch: Long = 0L,
    var reinitPendingSeekMs: Long? = null,
    var reinitPendingFallbackPaused: Boolean? = null,
    var desiredPaused: Boolean? = null,
    var unconfirmedSeekMs: Long? = null,
    val pendingInitialStarts: MutableList<PendingInitialStart> = mutableListOf(),
    val trackRestore: MpvTrackRestoreState = MpvTrackRestoreState(),
)

private data class PendingReinit(
    val targetBackend: RenderBackend,
    var config: PlayerConfig,
    val caBundlePath: String?,
    val activeLoad: ActiveLoad,
    var restorePosMs: Long,
    val wasPaused: Boolean,
    var wasRate: Float,
    var wasVolume: Int,
    var wasMuted: Boolean,
    val errorMessage: String,
)

/** 统一配置映射表：同一套共享规则驱动 init（setOptionString）与运行时热更新（setPropertyString）。 */
internal object MpvConfigSpec {
    fun initOptions(
        config: PlayerConfig,
        backend: RenderBackend,
        hdrCapable: Boolean,
        caBundlePath: String?,
        hasLogger: Boolean,
        forceCopyOnOpenGl: Boolean = false,
    ): List<Pair<String, String>> = buildList(32) {
        add("vo" to config.vo)
        if (backend == RenderBackend.VULKAN) {
            add("gpu-context" to "androidvk"); add("gpu-api" to "vulkan"); add("fbo-format" to "rgba16f")
        } else {
            add("gpu-context" to "android"); add("gpu-api" to "opengl")
        }
        add("audio-channels" to "7.1,5.1,stereo")
        add("audio-pitch-correction" to "yes")
        add("af" to "scaletempo2=min-speed=${config.minSpeed}:max-speed=${config.maxSpeed}")
        add("cache" to "yes"); add("demuxer-seekable-cache" to "yes")
        add("demuxer-seekable-cache-min" to "75%"); add("cache-on-disk" to "no")
        add("vd-lavc-threads" to "0"); add("framedrop" to "vo")
        add("keepaspect" to "yes"); add("panscan" to "0")
        add("video-scale-x" to "1"); add("video-scale-y" to "1"); add("video-zoom" to "0")
        add("sub-scale-by-window" to "yes"); add("sub-use-margins" to "yes")
        add("keep-open" to "yes"); add("pause" to "yes")
        add("network-timeout" to "30")
        add("user-agent" to "Mozilla/5.0 (Linux; Android) UvUPlayer")
        add("log-level" to if (hasLogger) config.logLevel else "error")
        appendMutableOptions(
            this,
            config,
            previousConfig = null,
            backend,
            hdrCapable,
            caBundlePath,
            explicitClearWhenAbsent = false,
            forceCopyOnOpenGl = forceCopyOnOpenGl,
        )
    }

    fun runtimeProperties(
        config: PlayerConfig,
        previousConfig: PlayerConfig? = null,
        caBundlePath: String?,
        backend: RenderBackend,
        hdrCapable: Boolean,
        forceCopyOnOpenGl: Boolean = false,
    ): List<Pair<String, String>> = buildList(18) {
        appendMutableOptions(
            this,
            config,
            previousConfig,
            backend,
            hdrCapable,
            caBundlePath,
            explicitClearWhenAbsent = true,
            forceCopyOnOpenGl = forceCopyOnOpenGl,
        )
        appendSubtitleStyleStringProperties(this, config, previousConfig)
    }

    fun subtitleStyleStringProperties(
        config: PlayerConfig,
        previousConfig: PlayerConfig? = null,
    ): List<Pair<String, String>> = buildList(6) {
        appendSubtitleStyleStringProperties(this, config, previousConfig)
    }

    fun effectiveHwdec(
        requestedHwdec: String,
        backend: RenderBackend,
        forceCopyOnOpenGl: Boolean = false,
    ): String = when {
        requestedHwdec == "no" -> "no"
        backend == RenderBackend.VULKAN -> "mediacodec-copy"
        forceCopyOnOpenGl && (requestedHwdec == "mediacodec" || requestedHwdec == "auto") -> "mediacodec-copy"
        else -> requestedHwdec
    }

    fun effectiveHdrTriple(mode: HdrMode, backend: RenderBackend, hdrCapable: Boolean): Triple<String, String, String> =
        resolveHdrPropertyTriple(if (backend == RenderBackend.VULKAN) mode else HdrMode.TONE_MAP_SDR, hdrCapable)

    private fun appendMutableOptions(
        target: MutableList<Pair<String, String>>,
        config: PlayerConfig,
        previousConfig: PlayerConfig?,
        backend: RenderBackend,
        hdrCapable: Boolean,
        caBundlePath: String?,
        explicitClearWhenAbsent: Boolean,
        forceCopyOnOpenGl: Boolean = false,
    ) {
        val httpOptions = config.mpvHttpOptions()
        if (explicitClearWhenAbsent) {
            target += "http-header-fields" to (httpOptions.headerFields ?: "")
            target += "stream-lavf-o" to (httpOptions.streamLavfOptions ?: "")
        } else {
            httpOptions.headerFields?.let { target += "http-header-fields" to it }
            httpOptions.streamLavfOptions?.let { target += "stream-lavf-o" to it }
        }
        when {
            config.allowTlsInsecure -> {
                if (explicitClearWhenAbsent) target += "tls-ca-file" to ""
                target += "tls-verify" to "no"
            }
            caBundlePath != null -> {
                target += "tls-ca-file" to caBundlePath
                target += "tls-verify" to "yes"
            }
            else -> {
                if (explicitClearWhenAbsent) target += "tls-ca-file" to ""
                target += "tls-verify" to "yes"
            }
        }
        if (previousConfig == null || previousConfig.hwdec != config.hwdec) {
            target += "hwdec" to effectiveHwdec(config.hwdec, backend, forceCopyOnOpenGl)
        }
        if (previousConfig == null || previousConfig.audioOutput != config.audioOutput) {
            target += "ao" to config.audioOutput
        }
        if (previousConfig == null || previousConfig.hdrMode != config.hdrMode) {
            val (hint, tone, peak) = effectiveHdrTriple(config.hdrMode, backend, hdrCapable)
            target += "target-colorspace-hint" to hint
            target += "tone-mapping" to tone
            target += "hdr-compute-peak" to peak
        }
        if (previousConfig == null || previousConfig.cacheSize != config.cacheSize) {
            target += "demuxer-max-bytes" to "${config.cacheSize}MiB"
            target += "demuxer-max-back-bytes" to "${(config.cacheSize / 2).coerceIn(16, 64)}MiB"
        }
        if (previousConfig == null || previousConfig.cacheSecs != config.cacheSecs) {
            target += "cache-secs" to "${config.cacheSecs}"
        }
        if (previousConfig == null || previousConfig.subAuto != config.subAuto) {
            target += "sub-auto" to config.subAuto
        }
        if (previousConfig == null || previousConfig.subCodepage != config.subCodepage) {
            target += "sub-codepage" to config.subCodepage
        }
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
        data class Property(override val owner: NativeMpv, val name: String, val value: Any?) : Native
        data class ErrorLog(override val owner: NativeMpv, val prefix: String, val level: Int, val text: String) : Native
        data class PositionConfirmed(override val owner: NativeMpv, val positionMs: Long) : Native
    }

    sealed interface User : EngineCmd {
        data class Action(val run: MpvEngineActor.() -> Unit) : User
        data class CompleteInitialFd(val loadId: Long, val url: String, val detachedFd: Int) : User
        data class FailInitialFd(val loadId: Long, val message: String, val cause: Throwable) : User
        data class CompleteReinitFd(
            val loadId: Long,
            val reinitEpoch: Long,
            val url: String,
            val detachedFd: Int?,
            val error: String?,
        ) : User
        data class BeginSourceSwitch(val completion: CompletableDeferred<Unit>) : User
        data class StartPlaybackAt(
            val positionMs: Long?,
            val autoUnpause: Boolean,
            val completion: CompletableDeferred<Boolean>,
        ) : User
        data class ReadDoubleProperty(val name: String, val completion: CompletableDeferred<Double?>) : User
        data class PrepareScreenshot(val completion: CompletableDeferred<MpvPlayerEngine.CleanVideoScreenshotState?>) : User
        data class Destroy(val completion: CompletableDeferred<Unit>) : User
        data object Release : User
    }
}

/**
 * 抗死锁双通道每引擎单线程 Actor：
 * - 独占线程 `mpv-actor-<id>` 串行执行全部 native 生命周期/控制/回调逻辑（0 内部锁、0 `synchronized`）；
 * - `nativeEvents`（`Channel.UNLIMITED`）永不背压 `libmpv event_thread`，严格保序承载低频原生事件与
 *   `MpvLogBridge` ERROR 日志，彻底消灭 `pthread_join` AB-BA 死锁与加载错误误判 EOF；
 * - 高频 `time-pos` 旁路直写 `_position`；
 * - 顶层 `SurfaceSlot` 独立于 `EnginePhase` 持久保活，后台 `SurfaceDestroyed` 故意不调 `MPVLib.detachSurface()`；
 * - `openReadOnly`（含首播与 HDR Reinit SMB/SAF `fdclose://` 重开）运行在外部 `Dispatchers.IO` 协程，
 *   以 `loadId + reinitEpoch + !released` 围栏保证失效/取消/失败时立即回收 FD；
 * - `Release` 排空销毁后自动关闭单线程 Executor（零进程常驻 native 生命周期线程）。
 */
internal class MpvEngineActor(
    private val nativeFactory: NativeMpvFactory,
    private val fdAccess: MpvDetachedFdAccess,
    private val loadTargetCoordinator: MpvLoadTargetCoordinator,
    private val remoteFdAccess: MpvRemoteFdAccess?,
    private val caBundleProvider: (PlayerConfig) -> String?,
    private val hdrCapable: () -> Boolean,
    private val logger: AppLogger?,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val vulkanUnavailableFuse: AtomicBoolean = AtomicBoolean(false),
    private val vulkanVoWatchdogTimeoutMs: Long = DEFAULT_VULKAN_VO_WATCHDOG_TIMEOUT_MS,
) : NativeMpvEventSink {

    private val actorId = nextActorId.incrementAndGet()
    private val actorExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "mpv-actor-$actorId").apply { isDaemon = true } }
    private val actorDispatcher = actorExecutor.asCoroutineDispatcher()
    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val nativeEvents = Channel<EngineCmd.Native>(Channel.UNLIMITED)
    private val commands = Channel<EngineCmd.User>(Channel.UNLIMITED)

    private val loadIdCounter = AtomicLong(0L)
    private val releaseRequested = AtomicBoolean(false)
    private val remoteFdClosed = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()
    private val loadReadyGate = MpvLoadReadyGate()

    @Volatile var released: Boolean = false
        private set
    @Volatile private var phaseSnapshot: EnginePhaseSnapshot = EnginePhaseSnapshot.IDLE
    @Volatile private var activeNativeOwner: NativeMpv? = null
    @Volatile private var hasUnconfirmedSeek: Boolean = false
    @Volatile private var activeFence: Pair<Long, Long> = 0L to 0L

    // 以下状态仅由 mpv-actor-<id> 单线程独占读写（0 锁）
    private var surface: SurfaceSlot = SurfaceSlot()
    private var phase: EnginePhase = EnginePhase.Idle
    private var pendingReinit: PendingReinit? = null
    private var vulkanVoWatchdogJob: Job? = null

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
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    init {
        actorScope.launch { runActorLoop() }
    }

    fun needsInit(): Boolean =
        !released && (phaseSnapshot == EnginePhaseSnapshot.IDLE || phaseSnapshot == EnginePhaseSnapshot.FAILED)

    fun postAction(block: MpvEngineActor.() -> Unit): Boolean =
        !released && commands.trySend(EngineCmd.User.Action(block)).isSuccess

    fun submitInit(config: PlayerConfig) {
        if (released) return
        if (phaseSnapshot == EnginePhaseSnapshot.IDLE || phaseSnapshot == EnginePhaseSnapshot.FAILED) {
            phaseSnapshot = EnginePhaseSnapshot.INITIALIZING
        }
        val caBundle = resolveCaBundleSafe(config)
        postAction { handleInit(config, caBundle) }
    }

    fun submitApplyRuntimeConfig(config: PlayerConfig) {
        if (released) return
        val caBundle = resolveCaBundleSafe(config)
        postAction { handleApplyRuntimeConfig(config, caBundle) }
    }

    fun submitLoad(url: String): Long {
        if (released) return 0L
        val loadId = loadIdCounter.incrementAndGet()
        loadReadyGate.onLoadStarted()
        if (!postAction { handleLoad(loadId, url) }) {
            loadReadyGate.publishError {}
        }
        return loadId
    }

    suspend fun beginSourceSwitch() {
        if (released) return
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(EngineCmd.User.BeginSourceSwitch(done)).isSuccess) done.await()
    }

    suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = loadReadyGate.awaitCurrentTerminal()

    suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean): Boolean {
        if (released) return false
        val done = CompletableDeferred<Boolean>()
        if (!commands.trySend(EngineCmd.User.StartPlaybackAt(positionMs, autoUnpause, done)).isSuccess) return false
        return withTimeoutOrNull(REINIT_START_WAIT_TIMEOUT_MS) { done.await() } ?: false
    }

    fun forceError(message: String) {
        val failedGen = loadReadyGate.publishError {
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = message, buffering = false, eof = false) }
        }
        logInfo("强制错误态: $message", LogLevel.WARN)
        postAction {
            currentActiveLoad()?.let(::failPendingStarts)
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            if (loadReadyGate.currentGeneration() == failedGen) {
                runNativeSafe("停止超时加载") { ready.mpv.command(arrayOf("stop")) }
            }
        }
    }

    suspend fun tryReadDoubleProperty(name: String, timeoutMs: Long = PROPERTY_READ_TIMEOUT_MS): Double? {
        if (released || phaseSnapshot != EnginePhaseSnapshot.READY) return null
        val done = CompletableDeferred<Double?>()
        if (!commands.trySend(EngineCmd.User.ReadDoubleProperty(name, done)).isSuccess) return null
        return withTimeoutOrNull(timeoutMs) { done.await() }
    }

    suspend fun prepareCleanVideoScreenshot(): MpvPlayerEngine.CleanVideoScreenshotState? {
        if (released) return null
        val done = CompletableDeferred<MpvPlayerEngine.CleanVideoScreenshotState?>()
        if (!commands.trySend(EngineCmd.User.PrepareScreenshot(done)).isSuccess) return null
        return done.await()
    }

    fun restoreAfterCleanVideoScreenshot(snapshot: MpvPlayerEngine.CleanVideoScreenshotState) {
        postAction {
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            runCatching {
                ready.mpv.setPropertyBoolean("sub-visibility", snapshot.subtitleVisible)
                ready.mpv.setPropertyInt("osd-level", snapshot.osdLevel)
            }.onFailure { err -> logInfo("截图后恢复字幕与 OSD 失败: ${err.javaClass.simpleName}", LogLevel.WARN) }
        }
    }

    suspend fun destroyAndAwait() {
        if (released) return
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(EngineCmd.User.Destroy(done)).isSuccess) done.await()
    }

    /** 非阻塞触发释放：立即短路原生桥并异步无锁中止远端 FD，Actor 排空后自动停线程。 */
    fun releaseAsync(): Deferred<Unit> {
        if (releaseRequested.compareAndSet(false, true)) {
            released = true
            ioScope.launch { abortRemoteFdAccess() }
            commands.trySend(EngineCmd.User.Release)
        }
        return releaseDone
    }

    // === NativeMpvEventSink（libmpv pthread 回调，严禁阻塞或持锁） ===

    override fun onNativeEvent(owner: NativeMpv, eventId: Int) {
        if (!released) nativeEvents.trySend(EngineCmd.Native.Event(owner, eventId))
    }

    override fun onNativeProperty(owner: NativeMpv, name: String, value: Any?) {
        if (!released) nativeEvents.trySend(EngineCmd.Native.Property(owner, name, value))
    }

    override fun onFastTimePos(owner: NativeMpv, positionMs: Long) {
        if (released || activeNativeOwner !== owner) return
        _position.value = positionMs
        if (positionMs > 0L && hasUnconfirmedSeek) {
            hasUnconfirmedSeek = false
            nativeEvents.trySend(EngineCmd.Native.PositionConfirmed(owner, positionMs))
        }
    }

    override fun onNativeErrorLog(owner: NativeMpv, prefix: String, level: Int, text: String) {
        if (!released) nativeEvents.trySend(EngineCmd.Native.ErrorLog(owner, prefix, level, text))
    }

    // === Actor 主循环 ===

    private suspend fun runActorLoop() {
        try {
            while (true) {
                if (releaseRequested.get()) { drainAndRelease(); break }
                val next: EngineCmd? = selectUnbiased {
                    commands.onReceiveCatching { it.getOrNull() }
                    nativeEvents.onReceiveCatching { it.getOrNull() }
                }
                if (next == null || releaseRequested.get() || next === EngineCmd.User.Release) {
                    drainAndRelease(); break
                }
                when (next) {
                    is EngineCmd.User -> handleUserCommand(next)
                    is EngineCmd.Native -> handleNativeCommand(next)
                }
            }
        } catch (error: Throwable) {
            logInfo("mpv actor 异常退出: ${error.javaClass.simpleName}: ${error.message}", LogLevel.ERROR)
            drainAndRelease()
        } finally {
            ioScope.cancel()
            actorDispatcher.close()
        }
    }

    private fun handleUserCommand(cmd: EngineCmd.User) {
        when (cmd) {
            is EngineCmd.User.Action -> cmd.run(this)
            is EngineCmd.User.CompleteInitialFd -> handleCompleteInitialFd(cmd)
            is EngineCmd.User.FailInitialFd -> handleFailInitialFd(cmd)
            is EngineCmd.User.CompleteReinitFd -> handleCompleteReinitFd(cmd)
            is EngineCmd.User.BeginSourceSwitch -> try {
                (phase as? EnginePhase.Ready)?.let { ready ->
                    ready.nativeFileSlots.onBeginSourceSwitch()
                    ready.activeLoad?.awaitingFileLoad = false
                    ready.activeLoad?.recentMpvLoadError = null
                }
            } finally {
                cmd.completion.complete(Unit)
            }
            is EngineCmd.User.StartPlaybackAt -> handleStartPlaybackAt(cmd)
            is EngineCmd.User.ReadDoubleProperty -> {
                if (!cmd.completion.isActive) return
                val value = (phase as? EnginePhase.Ready)?.let { r -> runCatching { r.mpv.getPropertyDouble(cmd.name) }.getOrNull() }
                cmd.completion.complete(value)
            }
            is EngineCmd.User.PrepareScreenshot -> handlePrepareScreenshot(cmd)
            is EngineCmd.User.Destroy -> handleDestroy(cmd)
            EngineCmd.User.Release -> Unit
        }
    }

    // === 生命周期 & Surface ===

    private fun handleInit(config: PlayerConfig, caBundlePath: String?) {
        if (phase is EnginePhase.Ready || phase is EnginePhase.Released || pendingReinit != null) {
            updatePhaseSnapshot(); return
        }
        pendingReinit = null
        _state.update { it.copy(status = PlaybackStatus.IDLE, buffering = false, error = null) }
        initNativeInstance(config, RenderBackend.OPENGL, caBundlePath, publishInitFailureState = true)
    }

    private fun initNativeInstance(
        config: PlayerConfig,
        backend: RenderBackend,
        caBundlePath: String?,
        publishInitFailureState: Boolean,
    ): EnginePhase.Ready? {
        var created: NativeMpv? = null
        var nativeInitialized = false
        return try {
            val mpv = nativeFactory.create() ?: throw IllegalStateException("MPVLib.create returned null")
            created = mpv
            val options = MpvConfigSpec.initOptions(
                config = config,
                backend = backend,
                hdrCapable = hdrCapable(),
                caBundlePath = caBundlePath,
                hasLogger = logger != null,
                forceCopyOnOpenGl = vulkanUnavailableFuse.get(),
            )
            runMpvInitializationSteps(
                applyOptions = {
                    options.forEach { (k, v) -> mpv.setOptionString(k, v) }
                    when {
                        config.allowTlsInsecure -> logInfo("tls-verify=no(用户已授权降级)", LogLevel.WARN)
                        caBundlePath != null -> logInfo("tls-ca-file=$caBundlePath verify=yes", LogLevel.INFO)
                        else -> logInfo("CA bundle 不可用, tls-verify=yes(未降级, 播放将失败)", LogLevel.INFO)
                    }
                    if (logger != null) logInfo("init log-level=${config.logLevel}", LogLevel.INFO)
                },
                initializeNative = { mpv.init(); nativeInitialized = true },
                registerObservers = { mpv.attachBridges(this); registerDefaultObservers(mpv) },
                applyInitialSubtitleStyle = { applySubtitleStyleDirect(mpv, config) },
                attachSurfaceAndPublish = {
                    val currentSurface = surface.current
                    if (currentSurface != null) {
                        mpv.attachSurface(currentSurface)
                        surface = surface.copy(attached = true, appliedSize = null)
                        applyPendingSurfaceSize(mpv)
                    } else {
                        surface = surface.copy(attached = false, appliedSize = null)
                    }
                    phase = EnginePhase.Ready(mpv, backend, config)
                    activeNativeOwner = mpv
                    updatePhaseSnapshot()
                    _surfaceAttached.value = (currentSurface != null)
                },
                checkActive = { if (released) throw CancellationException("engine released during init") },
            )
            phase as? EnginePhase.Ready
        } catch (error: Throwable) {
            created?.let { c ->
                c.deactivateBridges()
                destroyNativeTarget(c, detachSurface = nativeInitialized, stopBeforeDestroy = false)
            }
            activeNativeOwner = null
            // 保留 surface.current 与 latestSize 供失败后重试自动绑定
            surface = surface.copy(attached = false, appliedSize = null)
            if (released) {
                phase = EnginePhase.Released
                updatePhaseSnapshot()
                _surfaceAttached.value = false
            } else {
                phase = EnginePhase.Failed("mpv init failed")
                updatePhaseSnapshot()
                _surfaceAttached.value = false
                if (publishInitFailureState) {
                    _position.value = 0L; _mediaInfo.value = null; _tracks.value = TrackList()
                    _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = "mpv init failed") }
                }
                logInfo("mpv init 失败: ${error.javaClass.simpleName}: ${error.message}", LogLevel.ERROR)
            }
            null
        }
    }

    private fun handleApplyRuntimeConfig(config: PlayerConfig, caBundlePath: String?) {
        pendingReinit?.let { it.config = config; return }
        val ready = phase as? EnginePhase.Ready ?: return
        val previous = ready.config
        ready.config = config
        val properties = MpvConfigSpec.runtimeProperties(
            config = config,
            previousConfig = previous,
            caBundlePath = caBundlePath,
            backend = ready.backend,
            hdrCapable = hdrCapable(),
            forceCopyOnOpenGl = vulkanUnavailableFuse.get(),
        )
        runNativeSafe("applyRuntimeConfig") {
            val preserveDv5Swdec = ready.activeLoad?.let { it.autoSwdecForDvProfile5 && !it.userOverrodeHwdecForLoad } == true
            properties.forEach { (k, v) ->
                val adjusted = when {
                    preserveDv5Swdec && k == "hwdec" -> "no"
                    preserveDv5Swdec && k == "tone-mapping" && config.hdrMode == HdrMode.OFF -> "auto"
                    else -> v
                }
                ready.mpv.setPropertyString(k, adjusted)
            }
            if (previous.subtitleBold != config.subtitleBold) ready.mpv.setPropertyBoolean("sub-bold", config.subtitleBold)
        }
        if (config.allowTlsInsecure) logInfo("applyRuntimeConfig tls-verify=no(用户已授权降级)", LogLevel.WARN)
    }

    internal fun onSurfaceAvailable(newSurface: Any) {
        surface = SurfaceSlot(current = newSurface, generation = surface.generation + 1L)
        _surfaceAttached.value = false
        val ready = phase as? EnginePhase.Ready ?: return
        runNativeSafe("绑定视频 Surface") {
            ready.mpv.attachSurface(newSurface)
            surface = surface.copy(attached = true)
            _surfaceAttached.value = true
            applyPendingSurfaceSize(ready.mpv)
        }
    }

    internal fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (surface.current == null || width <= 0 || height <= 0) return
        val newSize = SurfaceSize(width, height)
        if (surface.latestSize == newSize && surface.appliedSize == newSize) return
        surface = surface.copy(latestSize = newSize)
        val ready = phase as? EnginePhase.Ready ?: return
        if (surface.attached) applyPendingSurfaceSize(ready.mpv)
    }

    internal fun onSurfaceDestroyed() {
        // 红线 #1：后台 surfaceDestroyed 故意不调 MPVLib.detachSurface()，保留 stale wid 防 gpu-next VO FATAL 黑屏
        surface = SurfaceSlot(generation = surface.generation + 1L)
        _surfaceAttached.value = false
    }

    private fun applyPendingSurfaceSize(mpv: NativeMpv) {
        val pending = surface.pendingSize ?: return
        val ok = runCatching { mpv.setPropertyString("android-surface-size", "${pending.width}x${pending.height}") }
            .onFailure { err -> logInfo("同步视频 Surface 尺寸失败: ${err.javaClass.simpleName}: ${err.message}", LogLevel.WARN) }
            .isSuccess
        if (ok) surface = surface.copy(appliedSize = pending)
    }

    // === 加载 & IO 侧 FD 围栏 ===

    private fun handleLoad(loadId: Long, url: String) {
        if (loadId != loadIdCounter.get()) return
        cancelVulkanWatchdog()
        pendingReinit?.let { interrupted ->
            failPendingStarts(interrupted.activeLoad)
            pendingReinit = null
            initNativeInstance(interrupted.config, RenderBackend.OPENGL, interrupted.caBundlePath, publishInitFailureState = false)
        }
        when (val current = phase) {
            is EnginePhase.Failed -> {
                logInfo("load: init 已失败, 保留原错误文案", LogLevel.ERROR)
                loadReadyGate.publishError {}
            }
            is EnginePhase.Idle, is EnginePhase.Released -> {
                loadReadyGate.publishError {
                    _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = "播放内核已释放, 请退出重进") }
                }
                logInfo("load: mpv 未就绪或已释放, 发布 ERROR", LogLevel.ERROR)
            }
            is EnginePhase.Ready -> {
                val prevLoad = current.activeLoad
                prevLoad?.let(::failPendingStarts)
                // 切集显式复位上一集的临时运行态（DV5 自动软解 / 字幕延迟 / 画面比例 / 缩放），杜绝跨集泄漏
                if (prevLoad != null) {
                    resetEpisodeRuntimeOverrides(current, prevLoad)
                }
                val nextLoad = ActiveLoad(loadId = loadId, url = url)
                current.activeLoad = nextLoad
                activeFence = loadId to 0L
                hasUnconfirmedSeek = false
                _position.value = 0L; _mediaInfo.value = null; _tracks.value = TrackList(); _chapters.value = emptyList()
                _state.update { it.copy(status = PlaybackStatus.IDLE, durationMs = 0L, eof = false, error = null, buffering = true) }
                if (loadTargetCoordinator.requiresDetachedFd(url)) {
                    launchDetachedFdOpen(loadId, reinitEpoch = 0L, url = url, isReinitRestore = false)
                } else {
                    dispatchNativeLoad(current, nextLoad, targetUrl = url, detachedFd = null, isReinitRestore = false)
                }
            }
        }
    }

    private fun resetEpisodeRuntimeOverrides(ready: EnginePhase.Ready, previous: ActiveLoad) {
        if (previous.autoSwdecForDvProfile5) {
            val restoredHwdec = MpvConfigSpec.effectiveHwdec(
                requestedHwdec = ready.config.hwdec,
                backend = ready.backend,
                forceCopyOnOpenGl = vulkanUnavailableFuse.get(),
            )
            val (hint, tone, peak) = MpvConfigSpec.effectiveHdrTriple(ready.config.hdrMode, ready.backend, hdrCapable())
            runNativeSafe("切集恢复硬解与 HDR 属性") {
                ready.mpv.setPropertyString("hwdec", restoredHwdec)
                ready.mpv.setPropertyString("target-colorspace-hint", hint)
                ready.mpv.setPropertyString("tone-mapping", tone)
                ready.mpv.setPropertyString("hdr-compute-peak", peak)
            }
        }
        if (previous.subDelaySec != 0.0) {
            runNativeSafe("切集归零字幕延迟") { ready.mpv.setPropertyDouble("sub-delay", 0.0) }
        }
        if (previous.videoAspectMode != VideoAspectMode.FIT || previous.videoZoom != "0.000") {
            runNativeSafe("切集复位画面比例与缩放") { applyVideoAspectModeDirect(ready.mpv, VideoAspectMode.FIT) }
        }
    }

    private fun handleCompleteInitialFd(cmd: EngineCmd.User.CompleteInitialFd) {
        val ready = phase as? EnginePhase.Ready
        val activeLoad = ready?.activeLoad
        if (released || ready == null || activeLoad == null ||
            activeLoad.loadId != cmd.loadId || activeLoad.reinitEpoch != 0L || loadIdCounter.get() != cmd.loadId
        ) {
            closeFdSafe(cmd.detachedFd); return
        }
        dispatchNativeLoad(ready, activeLoad, targetUrl = "fdclose://${cmd.detachedFd}", detachedFd = cmd.detachedFd, isReinitRestore = false)
    }

    private fun handleFailInitialFd(cmd: EngineCmd.User.FailInitialFd) {
        val activeLoad = (phase as? EnginePhase.Ready)?.activeLoad ?: return
        if (activeLoad.loadId != cmd.loadId || loadIdCounter.get() != cmd.loadId) return
        activeLoad.awaitingFileLoad = false
        failPendingStarts(activeLoad)
        loadReadyGate.publishError { _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = cmd.message) } }
        logInfo("加载打开 FD 失败: ${cmd.cause.javaClass.simpleName}", LogLevel.ERROR)
    }

    private fun dispatchNativeLoad(
        ready: EnginePhase.Ready,
        activeLoad: ActiveLoad,
        targetUrl: String,
        detachedFd: Int?,
        isReinitRestore: Boolean,
        publishErrorOnFailure: Boolean = true,
    ): Boolean = try {
        ready.nativeFileSlots.onNativeLoadDispatched()
        if (!isReinitRestore) ready.mpv.setPropertyBoolean("pause", true)
        ready.mpv.command(arrayOf("loadfile", targetUrl, "replace"))
        true
    } catch (error: Throwable) {
        detachedFd?.let(::closeFdSafe)
        activeLoad.awaitingFileLoad = false
        if (publishErrorOnFailure) {
            failPendingStarts(activeLoad)
            val msg = playbackLoadFailureMessage(error)
            loadReadyGate.publishError { _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = msg) } }
        }
        logInfo("加载命令失败: ${error.javaClass.simpleName}", LogLevel.ERROR)
        false
    }

    private fun launchDetachedFdOpen(loadId: Long, reinitEpoch: Long, url: String, isReinitRestore: Boolean) {
        ioScope.launch {
            var openedFd: Int? = null
            try {
                val fd = fdAccess.openReadOnly(url)
                openedFd = fd
                if (released || loadIdCounter.get() != loadId || activeFence != (loadId to reinitEpoch)) {
                    openedFd = null; closeFdSafe(fd); return@launch
                }
                val cmd = if (isReinitRestore) EngineCmd.User.CompleteReinitFd(loadId, reinitEpoch, url, fd, null)
                else EngineCmd.User.CompleteInitialFd(loadId, url, fd)
                openedFd = null
                if (!commands.trySend(cmd).isSuccess) closeFdSafe(fd)
            } catch (error: Throwable) {
                openedFd?.let(::closeFdSafe)
                if (error is CancellationException) throw error
                if (!released && loadIdCounter.get() == loadId && activeFence == (loadId to reinitEpoch)) {
                    val msg = playbackLoadFailureMessage(error)
                    commands.trySend(
                        if (isReinitRestore) EngineCmd.User.CompleteReinitFd(loadId, reinitEpoch, url, null, msg)
                        else EngineCmd.User.FailInitialFd(loadId, msg, error),
                    )
                }
            }
        }
    }

    // === SDR <-> HDR 两阶段重建 ===

    private fun maybeSwitchRenderBackend(ready: EnginePhase.Ready, fromVideoReconfig: Boolean): Boolean {
        val activeLoad = ready.activeLoad ?: return false
        val gamma = runCatching { ready.mpv.getPropertyString("video-params/gamma") }.getOrNull()
        val decision = decideBackendSwitch(
            currentBackend = ready.backend,
            reinitDone = activeLoad.reinitDone,
            reiniting = pendingReinit != null,
            hdrMode = ready.config.hdrMode,
            displaySupportsHdr = hdrCapable(),
            gamma = gamma,
            isHdr = _mediaInfo.value?.hdrInfo?.isHDR == true,
            fromVideoReconfig = fromVideoReconfig,
            vulkanAvailable = !vulkanUnavailableFuse.get(),
        )
        val (targetBackend, errorMsg) = when (decision) {
            BackendSwitchDecision.NONE -> return false
            BackendSwitchDecision.SWITCH_TO_VULKAN -> { logInfo("HDR -> reinit Vulkan", LogLevel.INFO); RenderBackend.VULKAN to "HDR 模式切换失败" }
            BackendSwitchDecision.SWITCH_TO_OPENGL -> { logInfo("SDR/关闭直出 -> reinit OpenGL", LogLevel.INFO); RenderBackend.OPENGL to "SDR 模式回切失败" }
        }
        startTwoPhaseReinit(ready, activeLoad, targetBackend, errorMsg)
        return true
    }

    private fun startTwoPhaseReinit(
        ready: EnginePhase.Ready,
        activeLoad: ActiveLoad,
        targetBackend: RenderBackend,
        errorMessage: String,
    ) {
        cancelVulkanWatchdog()
        activeLoad.deferredRestoreForVulkanWatchdog = false
        activeLoad.recentMpvVoError = null
        activeLoad.reinitDone = true
        activeLoad.reinitEpoch += 1L
        activeLoad.awaitingFileLoad = true
        activeFence = activeLoad.loadId to activeLoad.reinitEpoch

        val curState = _state.value
        activeLoad.trackRestore.captureForReinit(activeLoad.url)?.let { snap ->
            logInfo("reinit 轨道快照 aid=${snap.audioId} sid=${snap.subtitleId} 外挂字幕=${snap.externalSubtitles.size}", LogLevel.INFO)
        }
        // 跨多轮 Reinit（OpenGL -> Vulkan -> OpenGL）无损保留续播位置与暂停意图
        val preservedPosMs = maxOf(
            _position.value,
            activeLoad.unconfirmedSeekMs ?: 0L,
            activeLoad.reinitPendingSeekMs ?: 0L,
        )
        val preservedPaused = activeLoad.reinitPendingFallbackPaused ?: curState.paused
        val snapshot = PendingReinit(
            targetBackend = targetBackend,
            config = ready.config,
            caBundlePath = resolveCaBundleSafe(ready.config),
            activeLoad = activeLoad,
            restorePosMs = preservedPosMs,
            wasPaused = preservedPaused,
            wasRate = curState.rate,
            wasVolume = curState.volume,
            wasMuted = curState.muted,
            errorMessage = errorMessage,
        )
        _state.update { it.copy(buffering = true) }

        ready.mpv.deactivateBridges()
        activeNativeOwner = null
        destroyNativeTarget(ready.mpv, detachSurface = true, stopBeforeDestroy = false)
        surface = surface.copy(attached = false, appliedSize = null)
        _surfaceAttached.value = false
        phase = EnginePhase.Idle
        pendingReinit = snapshot
        updatePhaseSnapshot()

        if (loadTargetCoordinator.requiresDetachedFd(activeLoad.url)) {
            launchDetachedFdOpen(activeLoad.loadId, activeLoad.reinitEpoch, activeLoad.url, isReinitRestore = true)
        } else {
            finishTwoPhaseReinit(snapshot, detachedFd = null, error = null)
        }
    }

    private fun handleCompleteReinitFd(cmd: EngineCmd.User.CompleteReinitFd) {
        val snapshot = pendingReinit
        if (released || snapshot == null || snapshot.activeLoad.loadId != cmd.loadId ||
            snapshot.activeLoad.reinitEpoch != cmd.reinitEpoch || loadIdCounter.get() != cmd.loadId
        ) {
            cmd.detachedFd?.let(::closeFdSafe); return
        }
        finishTwoPhaseReinit(snapshot, cmd.detachedFd, cmd.error)
    }

    private fun finishTwoPhaseReinit(snapshot: PendingReinit, detachedFd: Int?, error: String?) {
        pendingReinit = null
        val activeLoad = snapshot.activeLoad
        if (released || loadIdCounter.get() != activeLoad.loadId) {
            detachedFd?.let(::closeFdSafe); failPendingStarts(activeLoad); updatePhaseSnapshot(); return
        }
        if (error != null) {
            detachedFd?.let(::closeFdSafe); failPendingStarts(activeLoad)
            phase = EnginePhase.Failed(error); updatePhaseSnapshot()
            loadReadyGate.publishError { _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = error) } }
            return
        }
        var effectiveBackend = snapshot.targetBackend
        var newReady = initNativeInstance(snapshot.config, effectiveBackend, snapshot.caBundlePath, publishInitFailureState = false)
        // Mode 1: Vulkan 初始化返回 null -> 熔断并直接复用尚未移交的 detachedFd 立即回退 OpenGL SDR Tone-Mapping
        if (newReady == null && effectiveBackend == RenderBackend.VULKAN) {
            tripVulkanUnavailable("Mode1: initNativeInstance returned null")
            effectiveBackend = RenderBackend.OPENGL
            newReady = initNativeInstance(snapshot.config, RenderBackend.OPENGL, snapshot.caBundlePath, publishInitFailureState = false)
        }
        if (newReady == null) {
            detachedFd?.let(::closeFdSafe); failPendingStarts(activeLoad)
            loadReadyGate.publishError { _state.update { it.copy(status = PlaybackStatus.ERROR, buffering = false, error = snapshot.errorMessage) } }
            return
        }
        activeLoad.awaitingFileLoad = true
        activeLoad.recentMpvLoadError = null
        activeLoad.recentMpvVoError = null
        activeLoad.deferredRestoreForVulkanWatchdog = false
        // 重建窗口内（无活 mpv 期间）若用户切换了音轨/字幕轨或加了外挂字幕，重新快照以确保新后端完整重放
        activeLoad.trackRestore.captureForReinit(activeLoad.url)
        activeLoad.reinitPendingSeekMs = maxOf(snapshot.restorePosMs, activeLoad.unconfirmedSeekMs ?: 0L).takeIf { it > 500L }
        activeLoad.reinitPendingFallbackPaused = snapshot.wasPaused
        newReady.activeLoad = activeLoad

        val targetUrl = detachedFd?.let { "fdclose://$it" } ?: activeLoad.url
        val allowVulkanFallback = effectiveBackend == RenderBackend.VULKAN
        if (!dispatchNativeLoad(
                ready = newReady,
                activeLoad = activeLoad,
                targetUrl = targetUrl,
                detachedFd = detachedFd,
                isReinitRestore = true,
                publishErrorOnFailure = !allowVulkanFallback,
            )
        ) {
            if (allowVulkanFallback) {
                // Mode 2a: Vulkan loadfile 同步抛错 -> 熔断并走两阶段重建回退 OpenGL（安全重开 SMB/SAF FD）
                tripVulkanUnavailable("Mode2a: dispatchNativeLoad failed on Vulkan")
                startTwoPhaseReinit(newReady, activeLoad, RenderBackend.OPENGL, "SDR 色调映射回退失败")
                return
            }
            newReady.mpv.deactivateBridges()
            activeNativeOwner = null
            destroyNativeTarget(newReady.mpv, detachSurface = true, stopBeforeDestroy = false)
            surface = surface.copy(attached = false, appliedSize = null)
            _surfaceAttached.value = false
            phase = EnginePhase.Failed(snapshot.errorMessage)
            updatePhaseSnapshot()
            return
        }
        runNativeSafe("reinit 恢复倍速音量静音与单集运行态") {
            if (snapshot.wasRate != 1f) newReady.mpv.setPropertyDouble("speed", snapshot.wasRate.toDouble())
            if (snapshot.wasVolume != 100) newReady.mpv.setPropertyInt("volume", snapshot.wasVolume.coerceIn(0, 100))
            if (snapshot.wasMuted) newReady.mpv.setPropertyBoolean("mute", true)
            if (activeLoad.subDelaySec != 0.0) newReady.mpv.setPropertyDouble("sub-delay", activeLoad.subDelaySec)
            if (activeLoad.videoAspectMode != VideoAspectMode.FIT) {
                applyVideoAspectModeDirect(newReady.mpv, activeLoad.videoAspectMode)
            }
            if (activeLoad.videoZoom != "0.000") {
                newReady.mpv.setPropertyString("video-zoom", activeLoad.videoZoom)
            }
            if (activeLoad.autoSwdecForDvProfile5 && !activeLoad.userOverrodeHwdecForLoad) {
                newReady.mpv.setPropertyString("hwdec", "no")
                if (newReady.config.hdrMode == HdrMode.OFF) {
                    newReady.mpv.setPropertyString("tone-mapping", "auto")
                }
            }
        }
    }

    private fun tripVulkanUnavailable(reason: String) {
        val firstTrip = vulkanUnavailableFuse.compareAndSet(false, true)
        logInfo("Vulkan HDR 直通不可用（$reason），已熔断回退 OpenGL SDR 色调映射", LogLevel.WARN)
        if (firstTrip) {
            _userMessages.tryEmit(VULKAN_FALLBACK_TOAST)
        }
    }

    private fun triggerVulkanFallbackReinit(ready: EnginePhase.Ready, activeLoad: ActiveLoad, reason: String) {
        tripVulkanUnavailable(reason)
        startTwoPhaseReinit(ready, activeLoad, RenderBackend.OPENGL, "SDR 色调映射回退失败")
    }

    private fun cancelVulkanWatchdog() {
        vulkanVoWatchdogJob?.cancel()
        vulkanVoWatchdogJob = null
    }

    private fun startVulkanVoWatchdog(loadId: Long, reinitEpoch: Long) {
        cancelVulkanWatchdog()
        vulkanVoWatchdogJob = actorScope.launch {
            var remainingExtensions = MAX_WATCHDOG_BUFFERING_EXTENSIONS
            while (true) {
                delay(vulkanVoWatchdogTimeoutMs)
                if (released) return@launch
                val ready = phase as? EnginePhase.Ready ?: return@launch
                val activeLoad = ready.activeLoad ?: return@launch
                if (activeLoad.loadId != loadId || activeLoad.reinitEpoch != reinitEpoch) return@launch
                if (ready.backend != RenderBackend.VULKAN || !activeLoad.deferredRestoreForVulkanWatchdog) return@launch

                val currentVo = runCatching { ready.mpv.getPropertyString("current-vo") }.getOrNull()
                val rawW = runCatching { ready.mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
                if (!currentVo.isNullOrBlank() || rawW > 0) {
                    releaseDeferredVulkanStartIfPending(ready, activeLoad)
                    return@launch
                }
                val hasRealVideoTrack = _tracks.value.video.isNotEmpty()
                if (!hasRealVideoTrack) {
                    releaseDeferredVulkanStartIfPending(ready, activeLoad)
                    return@launch
                }
                if ((_state.value.buffering || !surface.attached) && remainingExtensions > 0) {
                    remainingExtensions--
                    continue
                }
                if (!surface.attached) {
                    // 后台 Surface 不可见时不误熔断，待回到前台恢复
                    releaseDeferredVulkanStartIfPending(ready, activeLoad)
                    return@launch
                }
                triggerVulkanFallbackReinit(
                    ready,
                    activeLoad,
                    "Mode3b: Vulkan VO silent black-screen watchdog expired (${vulkanVoWatchdogTimeoutMs}ms)",
                )
                return@launch
            }
        }
    }

    private fun releaseDeferredVulkanStartIfPending(ready: EnginePhase.Ready, activeLoad: ActiveLoad) {
        if (!activeLoad.deferredRestoreForVulkanWatchdog) return
        activeLoad.deferredRestoreForVulkanWatchdog = false
        cancelVulkanWatchdog()
        applyReinitRestorePlanIfPending(ready, activeLoad)
        flushPendingInitialStarts(ready, activeLoad)
    }

    private fun maybeApplyDvProfile5AutoSwdec(ready: EnginePhase.Ready, activeLoad: ActiveLoad, hdrInfo: HdrInfo?) {
        if (hdrInfo == null || !hdrInfo.isDolbyVisionProfile5) return
        if (activeLoad.autoSwdecForDvProfile5 || activeLoad.userOverrodeHwdecForLoad) return
        if (ready.config.hwdec == "no") return
        activeLoad.autoSwdecForDvProfile5 = true
        runNativeSafe("DV Profile 5 自动切换软解") {
            ready.mpv.setPropertyString("hwdec", "no")
            // 确保 libplacebo 执行 IPTPQc2 色彩重塑，即使 HDR 模式为 OFF 也不关 tone-mapping
            if (ready.config.hdrMode == HdrMode.OFF) {
                ready.mpv.setPropertyString("tone-mapping", "auto")
            }
        }
        logInfo("检测到 Dolby Vision Profile 5，已自动切换 hwdec=no 以通过 libplacebo 重塑色彩", LogLevel.INFO)
        _userMessages.tryEmit(DV5_SWDEC_TOAST)
    }

    private fun applyVideoAspectModeDirect(mpv: NativeMpv, mode: VideoAspectMode) {
        when (mode) {
            VideoAspectMode.FIT -> {
                mpv.setPropertyString("video-aspect-override", "-1")
                mpv.setPropertyString("panscan", "0")
                mpv.setPropertyString("keepaspect", "yes")
            }
            VideoAspectMode.FILL -> {
                mpv.setPropertyString("video-aspect-override", "-1")
                mpv.setPropertyString("panscan", "1")
                mpv.setPropertyString("keepaspect", "yes")
            }
            VideoAspectMode.STRETCH -> {
                mpv.setPropertyString("video-aspect-override", "-1")
                mpv.setPropertyString("panscan", "0")
                mpv.setPropertyString("keepaspect", "no")
            }
            VideoAspectMode.RATIO_16_9 -> {
                mpv.setPropertyString("video-aspect-override", "16:9")
                mpv.setPropertyString("panscan", "0")
                mpv.setPropertyString("keepaspect", "yes")
            }
            VideoAspectMode.RATIO_4_3 -> {
                mpv.setPropertyString("video-aspect-override", "4:3")
                mpv.setPropertyString("panscan", "0")
                mpv.setPropertyString("keepaspect", "yes")
            }
        }
        mpv.setPropertyString("video-zoom", "0.000")
    }

    // === 播放控制（仅在 Actor 线程调用） ===

    private fun currentActiveLoad(): ActiveLoad? = (phase as? EnginePhase.Ready)?.activeLoad ?: pendingReinit?.activeLoad

    private inline fun updateConfigOnActor(transform: (PlayerConfig) -> PlayerConfig): EnginePhase.Ready? {
        pendingReinit?.let { it.config = transform(it.config) }
        val ready = phase as? EnginePhase.Ready ?: return null
        ready.config = transform(ready.config)
        return ready
    }

    internal fun playOnActor() {
        currentActiveLoad()?.desiredPaused = false
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("继续播放") { it.mpv.setPropertyBoolean("pause", false) } }
    }

    internal fun pauseOnActor() {
        currentActiveLoad()?.desiredPaused = true
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("暂停播放") { it.mpv.setPropertyBoolean("pause", true) } }
    }

    internal fun seekOnActor(positionMs: Long) {
        if (positionMs > 0L) {
            currentActiveLoad()?.let { it.unconfirmedSeekMs = positionMs; hasUnconfirmedSeek = true }
            pendingReinit?.let { it.restorePosMs = maxOf(it.restorePosMs, positionMs) }
        }
        (phase as? EnginePhase.Ready)?.let { r ->
            runNativeSafe("跳转播放位置") { r.mpv.command(arrayOf("seek", "${positionMs / 1000.0}", "absolute")) }
        }
        logInfo("seek ${positionMs}ms", LogLevel.INFO)
    }

    internal fun setVolumeOnActor(volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        pendingReinit?.wasVolume = clamped
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("调整音量") { it.mpv.setPropertyInt("volume", clamped) } }
    }

    internal fun setRateOnActor(rate: Float) {
        pendingReinit?.wasRate = rate
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("调整倍速") { it.mpv.setPropertyDouble("speed", rate.toDouble()) } }
        logInfo("rate=$rate", LogLevel.INFO)
    }

    internal fun setMutedOnActor(muted: Boolean) {
        pendingReinit?.wasMuted = muted
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("切换静音") { it.mpv.setPropertyBoolean("mute", muted) } }
    }

    internal fun setAudioTrackOnActor(id: Int) {
        val activeLoad = currentActiveLoad()
        activeLoad?.trackRestore?.recordAudioSelection(id, _tracks.value.audio.firstOrNull { it.id == id })
        val ready = phase as? EnginePhase.Ready
        if (ready == null || activeLoad?.awaitingFileLoad == true) {
            activeLoad?.let { it.trackRestore.captureForReinit(it.url) }
        }
        ready?.let { runNativeSafe("切换音轨") { it.mpv.setPropertyInt("aid", id) } }
    }

    internal fun setSubtitleTrackOnActor(id: Int) {
        val activeLoad = currentActiveLoad()
        activeLoad?.trackRestore?.recordSubtitleSelection(id, _tracks.value.subtitle.firstOrNull { it.id == id })
        val ready = phase as? EnginePhase.Ready
        if (ready == null || activeLoad?.awaitingFileLoad == true) {
            activeLoad?.let { it.trackRestore.captureForReinit(it.url) }
        }
        ready?.let { runNativeSafe("切换字幕轨") { it.mpv.setPropertyInt("sid", id) } }
    }

    internal fun setVideoTrackOnActor(id: Int) {
        (phase as? EnginePhase.Ready)?.let { runNativeSafe("切换视频轨") { it.mpv.setPropertyInt("vid", id) } }
    }

    internal fun addExternalSubtitleOnActor(path: String, title: String?) {
        val activeLoad = currentActiveLoad()
        val ready = phase as? EnginePhase.Ready
        // 同步更新轨道恢复快照（若此前手动选过内封字幕，清除旧内封选择以防 HDR Reinit 回退到旧内封轨）
        activeLoad?.trackRestore?.recordExternalSubtitle(path, title, clearPickedSubtitle = true)
        // 仅在文件已加载完成时直发 sub-add；若处于 reinit 或 awaitingFileLoad 期间，记入快照待 FILE_LOADED 后统一重放，避免被未就绪 mpv 丢弃
        if (ready == null || activeLoad?.awaitingFileLoad == true) {
            activeLoad?.let { it.trackRestore.captureForReinit(it.url) }
            return
        }
        val args = if (!title.isNullOrBlank()) arrayOf("sub-add", path, "cached", title) else arrayOf("sub-add", path, "cached")
        runNativeSafe("加载外挂字幕") { ready.mpv.command(args) }
    }

    internal fun applySubtitleStyleOnActor(
        font: String, fontDir: String?, scale: Float, color: String, borderSize: Float, bold: Boolean, styleOverride: String,
    ) {
        val ready = updateConfigOnActor {
            it.copy(subtitleFont = font, subtitleFontDir = fontDir, subtitleScale = scale, subtitleColor = color, subtitleBorderSize = borderSize, subtitleBold = bold, subtitleStyleOverride = styleOverride)
        } ?: return
        runNativeSafe("应用字幕样式") { applySubtitleStyleDirect(ready.mpv, ready.config) }
    }

    internal fun setHwdecOnActor(mode: String) {
        currentActiveLoad()?.let { load ->
            load.userOverrodeHwdecForLoad = true
            load.autoSwdecForDvProfile5 = false
        }
        val ready = updateConfigOnActor { it.copy(hwdec = mode) } ?: return
        val effective = MpvConfigSpec.effectiveHwdec(
            requestedHwdec = mode,
            backend = ready.backend,
            forceCopyOnOpenGl = vulkanUnavailableFuse.get(),
        )
        runNativeSafe("切换硬件解码") { ready.mpv.setPropertyString("hwdec", effective) }
        logInfo("hwdec=$effective", LogLevel.INFO)
    }

    internal fun setAudioOutputOnActor(ao: String) {
        val ready = updateConfigOnActor { it.copy(audioOutput = ao) } ?: return
        runNativeSafe("切换音频输出") { ready.mpv.setPropertyString("ao", ao) }
    }

    internal fun setHdrModeOnActor(mode: HdrMode) {
        val ready = updateConfigOnActor { it.copy(hdrMode = mode) } ?: return
        val (hint, tone, peak) = MpvConfigSpec.effectiveHdrTriple(mode, ready.backend, hdrCapable())
        if (ready.backend != RenderBackend.VULKAN && mode == HdrMode.HDR_PASSTHROUGH) {
            logInfo("HDR 直通档在 OpenGL 后端不生效, 需 HDR 片源触发 reinit 到 Vulkan", LogLevel.WARN)
        }
        runNativeSafe("切换 HDR 模式") {
            val preserveDv5ToneMap = ready.activeLoad?.let { it.autoSwdecForDvProfile5 && !it.userOverrodeHwdecForLoad } == true &&
                mode == HdrMode.OFF
            ready.mpv.setPropertyString("target-colorspace-hint", hint)
            ready.mpv.setPropertyString("tone-mapping", if (preserveDv5ToneMap) "auto" else tone)
            ready.mpv.setPropertyString("hdr-compute-peak", peak)
        }
        logInfo("hdrMode=$mode backend=${ready.backend} hint=$hint", LogLevel.INFO)
    }

    internal fun setSubDelayOnActor(delaySec: Double) {
        currentActiveLoad()?.subDelaySec = delaySec
        val ready = phase as? EnginePhase.Ready ?: return
        runNativeSafe("调整字幕延迟") { ready.mpv.setPropertyDouble("sub-delay", delaySec) }
    }

    internal fun setVideoAspectModeOnActor(mode: VideoAspectMode) {
        currentActiveLoad()?.let { load ->
            load.videoAspectMode = mode
            load.videoZoom = "0.000"
        }
        val ready = phase as? EnginePhase.Ready ?: return
        runNativeSafe("切换画面比例") { applyVideoAspectModeDirect(ready.mpv, mode) }
    }

    internal fun setPropertyStringOnActor(name: String, value: String) {
        if (name == "video-zoom") {
            currentActiveLoad()?.videoZoom = value
        }
        val ready = updateConfigOnActor { cfg ->
            when (name) {
                "sub-scale" -> value.toFloatOrNull()?.let { cfg.copy(subtitleScale = it) } ?: cfg
                "sub-border-size" -> value.toFloatOrNull()?.let { cfg.copy(subtitleBorderSize = it) } ?: cfg
                "sub-bold" -> cfg.copy(subtitleBold = value.equals("yes", true) || value.equals("true", true))
                "sub-ass-override" -> cfg.copy(subtitleStyleOverride = value)
                else -> cfg
            }
        } ?: return
        runNativeSafe("设置 mpv 属性 $name") { ready.mpv.setPropertyString(name, value) }
    }

    private fun handleStartPlaybackAt(cmd: EngineCmd.User.StartPlaybackAt) {
        if (!cmd.completion.isActive) return
        val activeLoad = currentActiveLoad()
        if (released || activeLoad == null || phase is EnginePhase.Failed || phase is EnginePhase.Released) {
            cmd.completion.complete(false); return
        }
        if (cmd.autoUnpause) activeLoad.desiredPaused = false
        val ready = phase as? EnginePhase.Ready
        val start = PendingInitialStart(cmd.positionMs, cmd.autoUnpause, cmd.completion)
        if (ready == null || pendingReinit != null || activeLoad.awaitingFileLoad || activeLoad.deferredRestoreForVulkanWatchdog) {
            activeLoad.pendingInitialStarts += start
        } else {
            executeInitialStart(ready, activeLoad, start)
        }
    }

    private fun executeInitialStart(ready: EnginePhase.Ready, activeLoad: ActiveLoad, start: PendingInitialStart) {
        if (!start.completion.isActive) return
        val ok = runCatching {
            start.positionMs?.takeIf { it > 0L }?.let { targetMs ->
                activeLoad.unconfirmedSeekMs = targetMs; hasUnconfirmedSeek = true
                ready.mpv.command(arrayOf("seek", "${targetMs / 1000.0}", "absolute"))
                logInfo("续播 seek ${targetMs}ms", LogLevel.INFO)
            }
            if (start.autoUnpause && activeLoad.desiredPaused != true) ready.mpv.setPropertyBoolean("pause", false)
            true
        }.onFailure { err -> logInfo("续播启动失败: ${err.javaClass.simpleName}", LogLevel.ERROR) }.getOrDefault(false)
        start.completion.complete(ok)
    }

    private fun flushPendingInitialStarts(ready: EnginePhase.Ready, activeLoad: ActiveLoad) {
        if (activeLoad.pendingInitialStarts.isEmpty()) return
        val pending = activeLoad.pendingInitialStarts.toList()
        activeLoad.pendingInitialStarts.clear()
        pending.forEach { executeInitialStart(ready, activeLoad, it) }
    }

    private fun failPendingStarts(activeLoad: ActiveLoad) {
        if (activeLoad.pendingInitialStarts.isEmpty()) return
        val pending = activeLoad.pendingInitialStarts.toList()
        activeLoad.pendingInitialStarts.clear()
        pending.forEach { it.completion.complete(false) }
    }

    private fun handlePrepareScreenshot(cmd: EngineCmd.User.PrepareScreenshot) {
        if (!cmd.completion.isActive) return
        val ready = phase as? EnginePhase.Ready ?: run { cmd.completion.complete(null); return }
        try {
            val snap = MpvPlayerEngine.CleanVideoScreenshotState(
                subtitleVisible = ready.mpv.getPropertyBoolean("sub-visibility") ?: true,
                osdLevel = ready.mpv.getPropertyInt("osd-level") ?: 1,
            )
            try {
                ready.mpv.setPropertyBoolean("sub-visibility", false)
                ready.mpv.setPropertyInt("osd-level", 0)
                cmd.completion.complete(snap)
            } catch (error: Throwable) {
                runCatching { ready.mpv.setPropertyBoolean("sub-visibility", snap.subtitleVisible) }
                runCatching { ready.mpv.setPropertyInt("osd-level", snap.osdLevel) }
                cmd.completion.completeExceptionally(error)
            }
        } catch (error: Throwable) {
            cmd.completion.completeExceptionally(error)
        }
    }

    private fun handleDestroy(cmd: EngineCmd.User.Destroy) {
        try {
            cancelVulkanWatchdog()
            pendingReinit?.let { failPendingStarts(it.activeLoad) }
            pendingReinit = null
            (phase as? EnginePhase.Ready)?.let { ready ->
                ready.activeLoad?.let(::failPendingStarts)
                ready.mpv.deactivateBridges()
                activeNativeOwner = null
                destroyNativeTarget(ready.mpv, detachSurface = true, stopBeforeDestroy = false)
            }
            surface = surface.copy(attached = false, appliedSize = null)
            _surfaceAttached.value = false
            phase = EnginePhase.Idle
            updatePhaseSnapshot()
            _state.update { it.copy(status = PlaybackStatus.IDLE) }
        } finally {
            cmd.completion.complete(Unit)
        }
    }

    // === 原生事件与错误日志处理（同一 unbounded FIFO 通道严格保序） ===

    private fun handleNativeCommand(cmd: EngineCmd.Native) {
        val ready = phase as? EnginePhase.Ready ?: return
        if (ready.mpv !== cmd.owner) return
        when (cmd) {
            is EngineCmd.Native.ErrorLog -> ready.activeLoad?.let { load ->
                if (ready.backend == RenderBackend.VULKAN &&
                    !ready.nativeFileSlots.isReplacingActive &&
                    cmd.level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR &&
                    isVulkanVoErrorLog(cmd.prefix, cmd.text)
                ) {
                    val trimmed = cmd.text.trim()
                    load.recentMpvVoError = if (cmd.prefix.isNotBlank()) "${cmd.prefix}: $trimmed" else trimmed
                }
                extractMpvLoadLogError(
                    prefix = cmd.prefix, level = cmd.level,
                    errorThresholdLevel = MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR,
                    text = cmd.text, awaitingFileLoad = load.awaitingFileLoad,
                    replacingFile = ready.nativeFileSlots.isReplacingActive,
                )?.let { load.recentMpvLoadError = it }
            }
            is EngineCmd.Native.Event -> handleNativeEvent(ready, cmd.eventId)
            is EngineCmd.Native.Property -> handleNativeProperty(ready, cmd.name, cmd.value)
            is EngineCmd.Native.PositionConfirmed -> if (cmd.positionMs > 0L) ready.activeLoad?.unconfirmedSeekMs = null
        }
    }

    private fun handleNativeEvent(ready: EnginePhase.Ready, eventId: Int) {
        val E = MPVLib.MpvEvent
        when (eventId) {
            E.MPV_EVENT_FILE_LOADED -> {
                ready.nativeFileSlots.onFileLoaded()
                val activeLoad = ready.activeLoad
                activeLoad?.awaitingFileLoad = false
                activeLoad?.recentMpvLoadError = null
                updateTrackList(ready)
                updateMediaInfoSnapshot(ready)
                updateChapterList(ready)
                if (activeLoad != null) {
                    maybeApplyDvProfile5AutoSwdec(ready, activeLoad, _mediaInfo.value?.hdrInfo)
                }
                // Vulkan 失败模式 3（静默丢视频黑屏）：仅在存在真实视频轨（非纯音频/非伪封面轨）时检测
                if (ready.backend == RenderBackend.VULKAN && activeLoad != null) {
                    val hasRealVideoTrack = _tracks.value.video.isNotEmpty()
                    val currentVo = runCatching { ready.mpv.getPropertyString("current-vo") }.getOrNull()
                    val rawW = runCatching { ready.mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
                    if (activeLoad.recentMpvVoError != null && currentVo.isNullOrBlank() && hasRealVideoTrack) {
                        // Mode 3a 快速通道：已捕获 VO/Vulkan 错误且无 current-vo -> 立即熔断回退 OpenGL
                        triggerVulkanFallbackReinit(ready, activeLoad, "Mode3a: ${activeLoad.recentMpvVoError}")
                        return
                    }
                    if (currentVo.isNullOrBlank() && rawW <= 0 && hasRealVideoTrack && surface.attached) {
                        // Mode 3b 看门狗通道：暂缓恢复位置/起播，等待 VIDEO_RECONFIG 确认出画或看门狗到期回退 OpenGL
                        if (!loadReadyGate.tryPublishReady {
                                _state.update {
                                    if (it.status == PlaybackStatus.ERROR) it else it.copy(status = PlaybackStatus.READY, eof = false)
                                }
                            }
                        ) {
                            logInfo("忽略强制错误后迟到的 FILE_LOADED", LogLevel.WARN); return
                        }
                        _position.value = 0L
                        activeLoad.deferredRestoreForVulkanWatchdog = true
                        startVulkanVoWatchdog(activeLoad.loadId, activeLoad.reinitEpoch)
                        return
                    }
                }
                if (!loadReadyGate.tryPublishReady {
                        _state.update {
                            if (it.status == PlaybackStatus.ERROR) it else it.copy(status = PlaybackStatus.READY, eof = false)
                        }
                    }
                ) {
                    logInfo("忽略强制错误后迟到的 FILE_LOADED", LogLevel.WARN); return
                }
                _position.value = 0L
                logInfo("READY", LogLevel.INFO)
                if (maybeSwitchRenderBackend(ready, fromVideoReconfig = false)) return
                if (activeLoad != null) {
                    applyReinitRestorePlanIfPending(ready, activeLoad)
                    flushPendingInitialStarts(ready, activeLoad)
                }
            }
            E.MPV_EVENT_END_FILE -> {
                val absorbedReplaced = ready.nativeFileSlots.onEndFile()
                val activeLoad = ready.activeLoad
                if (!loadReadyGate.shouldPublishTerminalEvent()) {
                    activeLoad?.recentMpvLoadError = null; logInfo("忽略强制错误后的 END_FILE", LogLevel.INFO); return
                }
                if (absorbedReplaced) {
                    activeLoad?.recentMpvLoadError = null; logInfo("END_FILE(replace) 忽略: 旧文件被替换, 新文件加载中", LogLevel.INFO); return
                }
                val fileError = resolveMpvEndFileError(
                    recentLoadError = activeLoad?.recentMpvLoadError,
                    awaitingFileLoad = activeLoad?.awaitingFileLoad == true,
                    replacingFile = false,
                    released = released,
                )
                // Mode 2b: Vulkan 在首次 FILE_LOADED 前因 VO/GPU/Vulkan 错误触发 END_FILE（严格排除网络/文件错误）-> 自动回退 OpenGL
                if (ready.backend == RenderBackend.VULKAN &&
                    activeLoad != null &&
                    activeLoad.awaitingFileLoad &&
                    (activeLoad.recentMpvVoError != null || (fileError != null && isVulkanVoErrorLog("", fileError)))
                ) {
                    triggerVulkanFallbackReinit(ready, activeLoad, "Mode2b: ${activeLoad.recentMpvVoError ?: fileError}")
                    return
                }
                if (fileError != null) {
                    cancelVulkanWatchdog()
                    activeLoad?.awaitingFileLoad = false; activeLoad?.recentMpvLoadError = null
                    activeLoad?.let(::failPendingStarts)
                    loadReadyGate.publishError {
                        _state.update { it.copy(status = PlaybackStatus.ERROR, error = fileError, eof = false, buffering = false) }
                    }
                    logInfo("播放失败: $fileError", LogLevel.ERROR)
                } else {
                    cancelVulkanWatchdog()
                    activeLoad?.awaitingFileLoad = false
                    _state.update { it.copy(status = PlaybackStatus.ENDED, eof = true, buffering = false) }
                }
            }
            E.MPV_EVENT_VIDEO_RECONFIG -> {
                updateMediaInfoSnapshot(ready)
                val info = _mediaInfo.value
                info?.let { logInfo("reconfig ${it.width}x${it.height}", LogLevel.INFO) }
                ready.activeLoad?.let { load ->
                    maybeApplyDvProfile5AutoSwdec(ready, load, info?.hdrInfo)
                    if (load.deferredRestoreForVulkanWatchdog) {
                        val currentVo = runCatching { ready.mpv.getPropertyString("current-vo") }.getOrNull()
                        val rawW = runCatching { ready.mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
                        if (rawW > 0 || !currentVo.isNullOrBlank()) {
                            releaseDeferredVulkanStartIfPending(ready, load)
                        }
                    }
                }
                maybeSwitchRenderBackend(ready, fromVideoReconfig = true)
            }
            E.MPV_EVENT_SEEK -> _state.update { it.copy(buffering = true) }
            E.MPV_EVENT_PLAYBACK_RESTART -> _state.update { it.copy(buffering = false) }
        }
    }

    private fun applyReinitRestorePlanIfPending(ready: EnginePhase.Ready, activeLoad: ActiveLoad) {
        val seekMs = activeLoad.reinitPendingSeekMs?.takeIf { it > 500L }.also { activeLoad.reinitPendingSeekMs = null }
        val fallbackPaused = activeLoad.reinitPendingFallbackPaused.also { activeLoad.reinitPendingFallbackPaused = null }
        val plan = resolveMpvReinitRestoreTransaction(seekMs, fallbackPaused) { fallback ->
            if (activeLoad.pendingInitialStarts.isNotEmpty()) null else (activeLoad.desiredPaused ?: fallback)
        }
        if (!plan.hasActions) return
        runNativeSafe("reinit 恢复位置与播放态") {
            plan.seekMs?.let { ready.mpv.command(arrayOf("seek", "${it / 1000.0}", "absolute")) }
            plan.targetPaused?.let { ready.mpv.setPropertyBoolean("pause", it) }
        }
    }

    private fun handleNativeProperty(ready: EnginePhase.Ready, name: String, value: Any?) {
        try {
            when (name) {
                "duration" -> {
                    val durMs = (((value as? Double) ?: 0.0) * 1000).toLong()
                    _state.update { it.copy(durationMs = durMs) }
                    _mediaInfo.update { it?.copy(durationMs = durMs) }
                }
                "pause" -> (value as? Boolean)?.let { paused ->
                    val awaiting = ready.activeLoad?.awaitingFileLoad == true
                    _state.update {
                        val status = when {
                            it.status == PlaybackStatus.ERROR || it.status == PlaybackStatus.ENDED -> it.status
                            awaiting && it.status == PlaybackStatus.IDLE -> PlaybackStatus.IDLE
                            paused -> PlaybackStatus.PAUSED
                            else -> PlaybackStatus.PLAYING
                        }
                        it.copy(paused = paused, status = status)
                    }
                }
                "paused-for-cache" -> _state.update { it.copy(buffering = (value as? Boolean) ?: false) }
                "eof-reached" -> _state.update { it.copy(eof = (value as? Boolean) ?: false) }
                "volume" -> _state.update { it.copy(volume = (value as? Number)?.toInt() ?: it.volume) }
                "mute" -> _state.update { it.copy(muted = (value as? Boolean) ?: false) }
                "speed" -> _state.update { it.copy(rate = ((value as? Double)?.toFloat()) ?: it.rate) }
                "hwdec-current" -> (value as? String)?.let { v -> _mediaInfo.update { it?.copy(hwdecCurrent = v) } }
                "video-params/gamma", "video-params/primaries", "video-params/colormatrix" -> updateHdrInfo(ready)
                "video-params/rotate" -> _mediaInfo.update { it?.copy(rotation = ((value as? Long)?.toInt()) ?: 0) }
                "video-params/w" -> (value as? Long)?.toInt()?.takeIf { it > 0 }?.let { w ->
                    _mediaInfo.update { it?.copy(width = w) }
                    ready.activeLoad?.let { load ->
                        if (load.deferredRestoreForVulkanWatchdog) {
                            releaseDeferredVulkanStartIfPending(ready, load)
                        }
                    }
                }
                "video-params/h" -> (value as? Long)?.toInt()?.takeIf { it > 0 }?.let { h -> _mediaInfo.update { it?.copy(height = h) } }
                "track-list/count" -> updateTrackList(ready)
            }
        } catch (_: ClassCastException) { /* 回调收到意外类型，安全忽略 */ }
    }

    private fun readSelectedVideoDolbyVisionProfile(m: NativeMpv): Int? {
        val count = m.getPropertyInt("track-list/count") ?: return null
        var fallbackProfile: Int? = null
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "video") continue
            if (m.getPropertyBoolean("track-list/$i/albumart") == true) continue
            val profile = m.getPropertyInt("track-list/$i/dolby-vision-profile")?.takeIf { it > 0 } ?: continue
            if (m.getPropertyBoolean("track-list/$i/selected") == true) return profile
            if (fallbackProfile == null) fallbackProfile = profile
        }
        return fallbackProfile
    }

    private fun updateMediaInfoSnapshot(ready: EnginePhase.Ready) {
        val m = ready.mpv
        val rawW = m.getPropertyInt("video-params/w") ?: 0
        val rawH = m.getPropertyInt("video-params/h") ?: 0
        val gamma = m.getPropertyString("video-params/gamma")
        val primaries = m.getPropertyString("video-params/primaries")
        val colormatrix = m.getPropertyString("video-params/colormatrix")
        val maxCll = m.getPropertyDouble("video-params/max-cll") ?: 0.0
        val dvProfile = readSelectedVideoDolbyVisionProfile(m)
        _mediaInfo.update { existing ->
            (existing ?: MediaInfo()).copy(
                title = m.getPropertyString("media-title") ?: existing?.title,
                filePath = m.getPropertyString("path") ?: existing?.filePath,
                containerFormat = m.getPropertyString("file-format") ?: existing?.containerFormat,
                videoCodec = m.getPropertyString("video-codec") ?: existing?.videoCodec,
                audioCodec = m.getPropertyString("audio-codec") ?: existing?.audioCodec,
                width = rawW.takeIf { it > 0 } ?: existing?.width ?: 0,
                height = rawH.takeIf { it > 0 } ?: existing?.height ?: 0,
                fps = m.getPropertyDouble("container-fps") ?: existing?.fps ?: 0.0,
                videoBitrate = m.getPropertyInt("video-bitrate") ?: existing?.videoBitrate ?: 0,
                audioBitrate = m.getPropertyInt("audio-bitrate") ?: existing?.audioBitrate ?: 0,
                audioSampleRate = m.getPropertyInt("audio-params/samplerate") ?: existing?.audioSampleRate ?: 0,
                audioChannels = m.getPropertyInt("audio-params/channel-count") ?: existing?.audioChannels ?: 0,
                durationMs = ((m.getPropertyDouble("duration") ?: 0.0) * 1000).toLong(),
                hdrInfo = resolveUpdatedHdrInfo(
                    gamma = gamma,
                    primaries = primaries,
                    maxCll = maxCll,
                    existing = existing?.hdrInfo,
                    colormatrix = colormatrix,
                    dolbyVisionProfile = dvProfile,
                ),
                hwdecCurrent = m.getPropertyString("hwdec-current") ?: existing?.hwdecCurrent,
                requestedHwdec = ready.config.hwdec,
                vo = m.getPropertyString("current-vo") ?: ready.config.vo,
                gpuApi = ready.backend.name.lowercase(),
                rotation = m.getPropertyInt("video-params/rotate") ?: 0,
            )
        }
    }

    private fun updateChapterList(ready: EnginePhase.Ready) {
        val m = ready.mpv
        val count = (m.getPropertyInt("chapter-list/count") ?: 0).coerceAtMost(200)
        if (count <= 0) {
            _chapters.value = emptyList()
            return
        }
        val list = buildList(count) {
            for (i in 0 until count) {
                val timeSec = m.getPropertyDouble("chapter-list/$i/time") ?: continue
                val title = m.getPropertyString("chapter-list/$i/title")?.trim().orEmpty()
                    .ifEmpty { "章节 ${i + 1}" }
                add(ChapterInfo(index = i, title = title, timeMs = (timeSec * 1000.0).toLong().coerceAtLeast(0L)))
            }
        }
        _chapters.value = list
    }

    private fun updateTrackList(ready: EnginePhase.Ready) {
        val m = ready.mpv
        val count = m.getPropertyInt("track-list/count") ?: 0
        val video = mutableListOf<TrackInfo>(); val audio = mutableListOf<TrackInfo>(); val sub = mutableListOf<TrackInfo>()
        var detectedDvProfile: Int? = null
        for (i in 0 until count) {
            val type = when (m.getPropertyString("track-list/$i/type")) {
                "video" -> TrackType.VIDEO; "audio" -> TrackType.AUDIO; "sub" -> TrackType.SUBTITLE; else -> continue
            }
            // 过滤内嵌 MJPEG/PNG 封面图伪视频轨，避免污染视频轨列表或误判纯音频为视频
            if (type == TrackType.VIDEO && m.getPropertyBoolean("track-list/$i/albumart") == true) {
                continue
            }
            val selected = m.getPropertyBoolean("track-list/$i/selected") == true
            if (type == TrackType.VIDEO) {
                val profile = m.getPropertyInt("track-list/$i/dolby-vision-profile")?.takeIf { it > 0 }
                if (profile != null && (selected || detectedDvProfile == null)) {
                    detectedDvProfile = profile
                }
            }
            val info = TrackInfo(
                id = m.getPropertyInt("track-list/$i/id") ?: continue,
                type = type,
                title = m.getPropertyString("track-list/$i/title"),
                lang = m.getPropertyString("track-list/$i/lang"),
                codec = m.getPropertyString("track-list/$i/codec"),
                external = m.getPropertyBoolean("track-list/$i/external") == true,
                selected = selected,
            )
            when (type) { TrackType.VIDEO -> video += info; TrackType.AUDIO -> audio += info; TrackType.SUBTITLE -> sub += info }
        }
        val trackList = TrackList(video, audio, sub)
        _tracks.value = trackList
        if (detectedDvProfile != null) {
            val merged = resolveUpdatedHdrInfo(
                gamma = m.getPropertyString("video-params/gamma"),
                primaries = m.getPropertyString("video-params/primaries"),
                maxCll = m.getPropertyDouble("video-params/max-cll") ?: 0.0,
                existing = _mediaInfo.value?.hdrInfo,
                colormatrix = m.getPropertyString("video-params/colormatrix"),
                dolbyVisionProfile = detectedDvProfile,
            )
            _mediaInfo.update { (it ?: MediaInfo()).copy(hdrInfo = merged) }
            ready.activeLoad?.let { maybeApplyDvProfile5AutoSwdec(ready, it, merged) }
        }
        val activeLoad = ready.activeLoad ?: return
        val actions = activeLoad.trackRestore.nextRestoreActions(activeLoad.url, trackList, TRACK_RESTORE_MAX_ATTEMPTS, ::logInfo)
        actions.externalSubtitlesToAdd.forEach { entry ->
            val args = if (!entry.title.isNullOrBlank()) arrayOf("sub-add", entry.path, "cached", entry.title) else arrayOf("sub-add", entry.path, "cached")
            runNativeSafe("reinit 恢复外挂字幕") { m.command(args) }
            logInfo("reinit 重放外挂字幕 path=${entry.path}", LogLevel.INFO)
        }
        actions.audioTrackIdToApply?.let { aid ->
            runNativeSafe("reinit 恢复音轨") { m.setPropertyInt("aid", aid) }
            logInfo("reinit 恢复音轨 id=$aid", LogLevel.INFO)
        }
        actions.subtitleTrackIdToApply?.let { sid ->
            runNativeSafe(if (sid == 0) "reinit 恢复字幕关闭" else "reinit 恢复字幕轨") { m.setPropertyInt("sid", sid) }
            logInfo(if (sid == 0) "reinit 恢复字幕关闭(sid=0)" else "reinit 恢复字幕轨 id=$sid", LogLevel.INFO)
        }
    }

    private fun updateHdrInfo(ready: EnginePhase.Ready) {
        val m = ready.mpv
        val hdr = resolveUpdatedHdrInfo(
            gamma = m.getPropertyString("video-params/gamma"),
            primaries = m.getPropertyString("video-params/primaries"),
            maxCll = m.getPropertyDouble("video-params/max-cll") ?: 0.0,
            existing = _mediaInfo.value?.hdrInfo,
            colormatrix = m.getPropertyString("video-params/colormatrix"),
            dolbyVisionProfile = readSelectedVideoDolbyVisionProfile(m),
        )
        _mediaInfo.update { it?.copy(hdrInfo = hdr) }
        ready.activeLoad?.let { activeLoad ->
            maybeApplyDvProfile5AutoSwdec(ready, activeLoad, hdr)
            // 10-bit HDR 在 OpenGL SDR 色调映射路径下避免 MediaCodec 零拷贝 SurfaceTexture 冻结/报错（如 MediaTek/MStar TV OMX.MS.HEVC.Decoder 0x80001013）
            if (ready.backend == RenderBackend.OPENGL &&
                hdr?.isHDR == true &&
                !hdr.isDolbyVisionProfile5 &&
                !activeLoad.autoSwdecForDvProfile5 &&
                !activeLoad.userOverrodeHwdecForLoad &&
                (vulkanUnavailableFuse.get() || !hdrCapable()) &&
                (ready.config.hwdec == "mediacodec" || ready.config.hwdec == "auto")
            ) {
                val cur = runCatching { m.getPropertyString("hwdec-current") }.getOrNull()
                if (cur != "mediacodec-copy") {
                    runNativeSafe("HDR OpenGL 切换 mediacodec-copy") {
                        m.setPropertyString("hwdec", "mediacodec-copy")
                    }
                    logInfo("OpenGL HDR-to-SDR 自动切换 mediacodec-copy 以避开零拷贝硬解异常", LogLevel.INFO)
                }
            }
        }
        maybeSwitchRenderBackend(ready, fromVideoReconfig = false)
    }

    // === 终态排空与释放 ===

    private fun drainAndRelease() {
        released = true
        cancelVulkanWatchdog()
        commands.close()
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            when (pending) {
                is EngineCmd.User.CompleteInitialFd -> closeFdSafe(pending.detachedFd)
                is EngineCmd.User.CompleteReinitFd -> pending.detachedFd?.let(::closeFdSafe)
                is EngineCmd.User.BeginSourceSwitch -> pending.completion.complete(Unit)
                is EngineCmd.User.StartPlaybackAt -> pending.completion.complete(false)
                is EngineCmd.User.ReadDoubleProperty -> pending.completion.complete(null)
                is EngineCmd.User.PrepareScreenshot -> pending.completion.complete(null)
                is EngineCmd.User.Destroy -> pending.completion.complete(Unit)
                else -> Unit
            }
        }
        nativeEvents.close()
        while (nativeEvents.tryReceive().isSuccess) { /* 丢弃陈旧事件 */ }
        pendingReinit?.let { failPendingStarts(it.activeLoad) }; pendingReinit = null
        (phase as? EnginePhase.Ready)?.activeLoad?.let(::failPendingStarts)
        try {
            abortRemoteFdAccess()
            (phase as? EnginePhase.Ready)?.let { ready ->
                ready.mpv.deactivateBridges()
                activeNativeOwner = null
                destroyNativeTarget(ready.mpv, detachSurface = true, stopBeforeDestroy = true)
            }
        } finally {
            surface = SurfaceSlot(); _surfaceAttached.value = false
            phase = EnginePhase.Released; updatePhaseSnapshot()
            closeRemoteFdAccessOnce()
            releaseDone.complete(Unit)
        }
    }

    // === 辅助 ===

    private fun registerDefaultObservers(m: NativeMpv) {
        val F = MPVLib.MpvFormat
        listOf(
            "time-pos" to F.MPV_FORMAT_DOUBLE, "duration" to F.MPV_FORMAT_DOUBLE,
            "pause" to F.MPV_FORMAT_FLAG, "paused-for-cache" to F.MPV_FORMAT_FLAG,
            "eof-reached" to F.MPV_FORMAT_FLAG, "volume" to F.MPV_FORMAT_INT64,
            "mute" to F.MPV_FORMAT_FLAG, "speed" to F.MPV_FORMAT_DOUBLE,
            "track-list/count" to F.MPV_FORMAT_INT64, "hwdec-current" to F.MPV_FORMAT_STRING,
            "video-params/gamma" to F.MPV_FORMAT_STRING, "video-params/primaries" to F.MPV_FORMAT_STRING,
            "video-params/colormatrix" to F.MPV_FORMAT_STRING,
            "video-params/rotate" to F.MPV_FORMAT_INT64,
            "video-params/w" to F.MPV_FORMAT_INT64, "video-params/h" to F.MPV_FORMAT_INT64,
        ).forEach { (prop, fmt) -> m.observeProperty(prop, fmt) }
    }

    private fun applySubtitleStyleDirect(m: NativeMpv, config: PlayerConfig) {
        MpvConfigSpec.subtitleStyleStringProperties(config, previousConfig = null).forEach { (k, v) -> m.setPropertyString(k, v) }
        m.setPropertyBoolean("sub-bold", config.subtitleBold)
    }

    private fun destroyNativeTarget(target: NativeMpv, detachSurface: Boolean, stopBeforeDestroy: Boolean) {
        if (stopBeforeDestroy) {
            runCatching { target.setPropertyBoolean("pause", true); target.command(arrayOf("stop")) }
                .onFailure { logInfo("退出时停止播放失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.WARN) }
        }
        if (detachSurface) {
            runCatching { target.detachSurface() }
                .onFailure { logInfo("detachSurface 失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.ERROR) }
        }
        runCatching { target.destroy() }
            .onFailure { logInfo("mpv destroy 失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.ERROR) }
    }

    private fun abortRemoteFdAccess() {
        runCatching { remoteFdAccess?.abortActive() }
            .onFailure { logInfo("中止活跃远程 fd 会话失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.WARN) }
    }

    private fun closeRemoteFdAccessOnce() {
        if (remoteFdClosed.compareAndSet(false, true)) {
            runCatching { (remoteFdAccess as? AutoCloseable)?.close() }
                .onFailure { logInfo("关闭远程 fd 会话失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.WARN) }
        }
    }

    private fun closeFdSafe(fd: Int) { runCatching { fdAccess.close(fd) } }

    private fun resolveCaBundleSafe(config: PlayerConfig): String? =
        if (config.allowTlsInsecure) null else runCatching { caBundleProvider(config) }.getOrNull()

    private fun updatePhaseSnapshot() {
        phaseSnapshot = when {
            released || phase is EnginePhase.Released -> EnginePhaseSnapshot.RELEASED
            pendingReinit != null -> EnginePhaseSnapshot.REINITING
            phase is EnginePhase.Ready -> EnginePhaseSnapshot.READY
            phase is EnginePhase.Failed -> EnginePhaseSnapshot.FAILED
            else -> EnginePhaseSnapshot.IDLE
        }
    }

    private inline fun runNativeSafe(description: String, action: () -> Unit) {
        runCatching(action).onFailure { logInfo("$description 失败: ${it.javaClass.simpleName}: ${it.message}", LogLevel.WARN) }
    }

    private fun logInfo(message: String, level: LogLevel) {
        runCatching { logger?.appEvent("engine", message, level) }
    }

    companion object {
        private val nextActorId = AtomicLong(0L)
        private const val TRACK_RESTORE_MAX_ATTEMPTS = 5
        private const val REINIT_START_WAIT_TIMEOUT_MS = 30_000L
        private const val PROPERTY_READ_TIMEOUT_MS = 150L
        internal const val DEFAULT_VULKAN_VO_WATCHDOG_TIMEOUT_MS = 2_500L
        private const val MAX_WATCHDOG_BUFFERING_EXTENSIONS = 3
        internal const val VULKAN_FALLBACK_TOAST = "HDR 直通不可用，已自动回退至 SDR 色调映射"
        internal const val DV5_SWDEC_TOAST = "检测到杜比视界 Profile 5，已自动切换软件解码以还原色彩"
    }
}
