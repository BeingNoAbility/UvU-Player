package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import android.view.Surface
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.platform.SystemCaBundle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 端 libmpv 播放引擎外观：
 * 将全部状态与原生调用委托给单线程双通道 [MpvEngineActor]，0 内部锁、0 `synchronized`、0 主线程 JNI 阻塞。
 *
 * 保留 `MpvPlayerEngine$MpvEventBridge` 与 `MpvPlayerEngine$MpvLogBridge` 类名与 R8 规则严格对齐。
 */
class MpvPlayerEngine internal constructor(
    private val platformInfo: PlatformInfo,
    private val logger: AppLogger? = null,
    remoteFdAccess: MpvRemoteFdAccess? = null,
    remoteFdSchemes: Set<String> = DEFAULT_REMOTE_FD_SCHEMES,
    private val androidContext: Context? = null,
    nativeFactory: NativeMpvFactory? = null,
    fdAccess: MpvDetachedFdAccess,
    caBundleProvider: (PlayerConfig) -> String?,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    vulkanUnavailableFuse: AtomicBoolean = AtomicBoolean(false),
    vulkanVoWatchdogTimeoutMs: Long = MpvEngineActor.DEFAULT_VULKAN_VO_WATCHDOG_TIMEOUT_MS,
) : AutoCloseable {

    constructor(
        context: Context,
        platformInfo: PlatformInfo,
        logger: AppLogger? = null,
        remoteFdAccess: MpvRemoteFdAccess? = null,
        remoteFdSchemes: Set<String> = DEFAULT_REMOTE_FD_SCHEMES,
    ) : this(
        platformInfo = platformInfo,
        logger = logger,
        remoteFdAccess = remoteFdAccess,
        remoteFdSchemes = remoteFdSchemes,
        androidContext = context.applicationContext,
        nativeFactory = null,
        fdAccess = AndroidMpvDetachedFdAccess(context.applicationContext, remoteFdAccess),
        caBundleProvider = { cfg -> if (cfg.allowTlsInsecure) null else SystemCaBundle.ensureBundle(context.applicationContext) },
        vulkanUnavailableFuse = processVulkanUnavailableFuse,
    )

    internal data class CleanVideoScreenshotState(
        val subtitleVisible: Boolean,
        val osdLevel: Int,
    )

    val kernelName: String = "MPV"

    private val loadTargetCoordinator = MpvLoadTargetCoordinator(
        fdAccess = fdAccess,
        registeredFdSchemes = (remoteFdSchemes + "content").filter { it.isNotBlank() }.toSet(),
    )

    private val actor: MpvEngineActor = MpvEngineActor(
        nativeFactory = NativeMpvFactory {
            val customFactory = nativeFactory
            if (customFactory != null) {
                customFactory.create()
            } else {
                val ctx = requireNotNull(androidContext) { "Android Context 未提供" }
                MPVLib.create(ctx)?.let(::AndroidNativeMpv)
            }
        },
        fdAccess = fdAccess,
        loadTargetCoordinator = loadTargetCoordinator,
        remoteFdAccess = remoteFdAccess,
        caBundleProvider = caBundleProvider,
        hdrCapable = { platformInfo.supportsHdr },
        logger = logger,
        ioDispatcher = ioDispatcher,
        vulkanUnavailableFuse = vulkanUnavailableFuse,
        vulkanVoWatchdogTimeoutMs = vulkanVoWatchdogTimeoutMs,
    )

    val state: StateFlow<PlayerState> = actor.state
    val position: StateFlow<Long> = actor.position
    val mediaInfo: StateFlow<MediaInfo?> = actor.mediaInfo
    val tracks: StateFlow<TrackList> = actor.tracks
    val chapters: StateFlow<List<ChapterInfo>> = actor.chapters
    val surfaceAttached: StateFlow<Boolean> = actor.surfaceAttached
    val userMessages: SharedFlow<String> = actor.userMessages

    // === 生命周期 ===

    /** 读 @Volatile 阶段快照零阻塞返回。 */
    fun needsInit(): Boolean = actor.needsInit()

    fun init(config: PlayerConfig) = actor.submitInit(config)

    fun applyRuntimeConfig(config: PlayerConfig) = actor.submitApplyRuntimeConfig(config)

    internal suspend fun beginSourceSwitch() = actor.beginSourceSwitch()

    suspend fun destroyAndAwait() = actor.destroyAndAwait()

    fun destroy() = runBlocking { actor.destroyAndAwait() }

    /** 非阻塞触发异步释放：立即短路事件桥、无锁中止远端 FD、Actor 排空销毁并停线程。 */
    fun releaseAsync(): Deferred<Unit> = actor.releaseAsync()

    suspend fun releaseAndAwait() {
        actor.releaseAsync().await()
    }

    override fun close() = runBlocking {
        actor.releaseAsync().await()
    }

    // === Surface ===

    fun attachSurface(surface: Surface) { actor.postAction { onSurfaceAvailable(surface) } }
    internal fun attachSurfaceAny(surface: Any) { actor.postAction { onSurfaceAvailable(surface) } }
    fun updateSurfaceSize(width: Int, height: Int) { actor.postAction { onSurfaceSizeChanged(width, height) } }
    fun detachSurface() { actor.postAction { onSurfaceDestroyed() } }

    // === 播放控制 ===

    fun load(url: String) { actor.submitLoad(url) }
    fun play() { actor.postAction { playOnActor() } }
    fun pause() { actor.postAction { pauseOnActor() } }
    fun seekTo(positionMs: Long) { actor.postAction { seekOnActor(positionMs) } }
    suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean = true): Boolean =
        actor.startPlaybackAt(positionMs, autoUnpause)
    fun setVolume(volume: Int) { actor.postAction { setVolumeOnActor(volume) } }
    fun setRate(rate: Float) { actor.postAction { setRateOnActor(rate) } }
    fun setMuted(muted: Boolean) { actor.postAction { setMutedOnActor(muted) } }
    fun forceError(message: String) = actor.forceError(message)
    suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = actor.awaitCurrentLoadTerminal()

    // === 轨道与字幕 ===

    fun setAudioTrack(id: Int) { actor.postAction { setAudioTrackOnActor(id) } }
    fun setSubtitleTrack(id: Int) { actor.postAction { setSubtitleTrackOnActor(id) } }
    fun setVideoTrack(id: Int) { actor.postAction { setVideoTrackOnActor(id) } }
    fun addExternalSubtitle(path: String, title: String? = null) { actor.postAction { addExternalSubtitleOnActor(path, title) } }
    fun applySubtitleStyle(
        font: String,
        fontDir: String?,
        scale: Float,
        color: String,
        borderSize: Float,
        bold: Boolean,
        styleOverride: String,
    ) {
        actor.postAction { applySubtitleStyleOnActor(font, fontDir, scale, color, borderSize, bold, styleOverride) }
    }

    // === 运行时热切换与透传 ===

    fun setHardwareDecoding(mode: String) { actor.postAction { setHwdecOnActor(mode) } }
    fun setAudioOutput(ao: String) { actor.postAction { setAudioOutputOnActor(ao) } }
    fun setHdrMode(mode: HdrMode) { actor.postAction { setHdrModeOnActor(mode) } }
    fun setSubDelay(delaySec: Double) { actor.postAction { setSubDelayOnActor(delaySec) } }
    fun setVideoAspectMode(mode: VideoAspectMode) { actor.postAction { setVideoAspectModeOnActor(mode) } }
    fun setPropertyString(name: String, value: String) { actor.postAction { setPropertyStringOnActor(name, value) } }

    /** 技术信息面板短超时 try-read；Actor 忙于 init/reinit 时返回 null 不堆积请求。 */
    suspend fun getPropertyDouble(name: String, timeoutMs: Long = 150L): Double? =
        actor.tryReadDoubleProperty(name, timeoutMs)

    internal suspend fun prepareCleanVideoScreenshot(): CleanVideoScreenshotState? =
        actor.prepareCleanVideoScreenshot()

    internal fun restoreAfterCleanVideoScreenshot(snapshot: CleanVideoScreenshotState) =
        actor.restoreAfterCleanVideoScreenshot(snapshot)

    // === Android 原生桥（保持 MpvPlayerEngine$MpvEventBridge / MpvLogBridge 类名与 consumer-rules.pro 严格一致） ===

    private inner class AndroidNativeMpv(
        private val raw: MPVLib,
    ) : NativeMpv {
        private var eventBridge: MpvEventBridge? = null
        private var logBridge: MpvLogBridge? = null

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

    /** libmpv EventObserver 原生入口：严禁阻塞或持锁，仅非阻塞入队或旁路写 time-pos。 */
    private inner class MpvEventBridge(
        private val owner: NativeMpv,
        private val sink: NativeMpvEventSink,
    ) : MPVLib.EventObserver {
        @Volatile var active: Boolean = true

        override fun event(eventId: Int) {
            if (!active || actor.released) return
            sink.onNativeEvent(owner, eventId)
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

    /** libmpv LogObserver 原生入口：ERROR 级别与事件同入 unbounded nativeEvents 严格保序，日志直转 AppLogger。 */
    private inner class MpvLogBridge(
        private val owner: NativeMpv,
        private val sink: NativeMpvEventSink,
    ) : MPVLib.LogObserver {
        @Volatile var active: Boolean = true

        override fun logMessage(prefix: String, level: Int, text: String) {
            if (active && !actor.released && level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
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

    companion object {
        /** 进程级 Vulkan 不可用熔断标志（仅由 Android 生产构造函数注入，单测默认隔离）。 */
        internal val processVulkanUnavailableFuse = AtomicBoolean(false)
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
): String? {
    val cleanedError = recentLoadError?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanedError != null && !replacingFile) return cleanedError
    if (awaitingFileLoad && !replacingFile && !released) return "Failed to open media"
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

    fun currentGeneration(): Long = state.value.generation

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

internal enum class RenderBackend { OPENGL, VULKAN }

internal enum class BackendSwitchDecision {
    NONE,
    SWITCH_TO_VULKAN,
    SWITCH_TO_OPENGL,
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

internal fun decideBackendSwitch(
    currentBackend: RenderBackend,
    reinitDone: Boolean,
    reiniting: Boolean,
    hdrMode: HdrMode,
    displaySupportsHdr: Boolean,
    gamma: String?,
    isHdr: Boolean,
    fromVideoReconfig: Boolean,
    vulkanAvailable: Boolean = true,
): BackendSwitchDecision {
    if (reiniting || reinitDone) return BackendSwitchDecision.NONE
    val wantPassthrough = hdrMode == HdrMode.HDR_PASSTHROUGH ||
        (hdrMode == HdrMode.AUTO && displaySupportsHdr)
    return when (currentBackend) {
        RenderBackend.OPENGL ->
            if (wantPassthrough && isHdr && vulkanAvailable) BackendSwitchDecision.SWITCH_TO_VULKAN
            else BackendSwitchDecision.NONE
        RenderBackend.VULKAN -> {
            val hdrDisabled = hdrMode == HdrMode.OFF || hdrMode == HdrMode.TONE_MAP_SDR
            val explicitSdrConfirmed = fromVideoReconfig && !gamma.isNullOrBlank() && !isHdr
            if (hdrDisabled || explicitSdrConfirmed) BackendSwitchDecision.SWITCH_TO_OPENGL
            else BackendSwitchDecision.NONE
        }
    }
}

private val NON_VO_ERROR_HINTS = listOf(
    "401", "403", "404", "unauthorized", "forbidden", "not found",
    "timed out", "timeout", "enoent", "no such file", "connection refused",
    "network unreachable", "http error",
)

private val VULKAN_VO_ERROR_HINTS = listOf(
    "vo/gpu-next", "androidvk", "vulkan", "libplacebo", "placebo",
    "failed to initialize vo", "error opening/initializing the selected video_out",
    "could not initialize video output", "error creating surface", "gpu-context",
    "vkcreate", "vk_", "gpu-next",
)

/** 判定 mpv 错误日志是否属于 Vulkan/VO 初始化失败（严格排除 401/403/404/超时/ENOENT 等网络与文件错误）。 */
internal fun isVulkanVoErrorLog(prefix: String, text: String): Boolean {
    val combined = "$prefix $text".lowercase()
    if (NON_VO_ERROR_HINTS.any { it in combined }) return false
    return VULKAN_VO_ERROR_HINTS.any { it in combined }
}

internal data class MpvReinitRestoreTransaction(
    val seekMs: Long?,
    val targetPaused: Boolean?,
) {
    val hasActions: Boolean
        get() = seekMs != null || targetPaused != null
}

internal fun resolveMpvReinitRestoreTransaction(
    pendingSeekMs: Long?,
    pendingFallbackPaused: Boolean?,
    resolvePauseTarget: (Boolean) -> Boolean?,
): MpvReinitRestoreTransaction = MpvReinitRestoreTransaction(
    seekMs = pendingSeekMs?.takeIf { it > 500L },
    targetPaused = pendingFallbackPaused?.let(resolvePauseTarget),
)

internal fun resolveHdrPropertyTriple(mode: HdrMode, hdrCapable: Boolean): Triple<String, String, String> = when (mode) {
    HdrMode.AUTO -> if (hdrCapable) Triple("yes", "auto", "auto") else Triple("no", "auto", "auto")
    HdrMode.TONE_MAP_SDR -> Triple("no", "auto", "auto")
    HdrMode.OFF -> Triple("no", "clip", "no")
    HdrMode.HDR_PASSTHROUGH -> Triple("yes", "clip", "no")
}

/** 精确跟踪 libmpv 原生文件槽位数与待吸收的旧文件 END_FILE 数（仅在 Actor 单线程内访问，0 锁）。 */
internal class MpvNativeFileReplaceTracker {
    private var activeNativeFiles: Int = 0
    private var pendingReplacedEndFiles: Int = 0
    private var abortingOldSource: Boolean = false

    val isReplacingActive: Boolean
        get() = pendingReplacedEndFiles > 0 || abortingOldSource

    val hasActiveNativeFile: Boolean
        get() = activeNativeFiles > 0

    fun reset() {
        activeNativeFiles = 0
        pendingReplacedEndFiles = 0
        abortingOldSource = false
    }

    fun onBeginSourceSwitch() {
        if (activeNativeFiles > 0) {
            abortingOldSource = true
        }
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

internal fun buildMpvRuntimeConfigProperties(
    config: PlayerConfig,
    previousConfig: PlayerConfig? = null,
    caBundlePath: String?,
    currentBackend: RenderBackend,
    hdrCapable: Boolean,
): List<Pair<String, String>> = MpvConfigSpec.runtimeProperties(
    config = config,
    previousConfig = previousConfig,
    caBundlePath = caBundlePath,
    backend = currentBackend,
    hdrCapable = hdrCapable,
)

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

internal data class MpvTrackMatch(val title: String?, val lang: String?, val external: Boolean)
internal data class MpvExternalSubtitleEntry(val path: String, val title: String?)
internal data class MpvTrackRestoreSnapshot(
    val sourceUrl: String?,
    val audioId: Int?,
    val audioMatch: MpvTrackMatch?,
    val audioSelectionGeneration: Long,
    val subtitleId: Int?,
    val subtitleMatch: MpvTrackMatch?,
    val subtitleSelectionGeneration: Long,
    val externalSubtitles: List<MpvExternalSubtitleEntry>,
    var externalReadded: Boolean = false,
    var audioRestored: Boolean = false,
    var subtitleRestored: Boolean = false,
    var attempts: Int = 0,
)

internal data class MpvTrackRestoreActions(
    val externalSubtitlesToAdd: List<MpvExternalSubtitleEntry> = emptyList(),
    val audioTrackIdToApply: Int? = null,
    val subtitleTrackIdToApply: Int? = null,
)

/** HDR reinit 轨道与外挂字幕快照（仅在 Actor 单线程内读写，0 锁）。 */
internal class MpvTrackRestoreState {
    private var audioSelectionGeneration: Long = 0L
    private var subtitleSelectionGeneration: Long = 0L
    var pickedAudioId: Int? = null
        private set
    var pickedAudioMatch: MpvTrackMatch? = null
        private set
    var pickedSubtitleId: Int? = null
        private set
    var pickedSubtitleMatch: MpvTrackMatch? = null
        private set
    private val externalSubtitles = mutableListOf<MpvExternalSubtitleEntry>()
    private var pendingSnapshot: MpvTrackRestoreSnapshot? = null

    fun currentExternalSubtitles(): List<MpvExternalSubtitleEntry> = externalSubtitles.toList()

    fun recordAudioSelection(id: Int, track: TrackInfo?) {
        audioSelectionGeneration++
        pickedAudioId = id
        pickedAudioMatch = track?.let { MpvTrackMatch(it.title, it.lang, it.external) }
    }

    fun recordSubtitleSelection(id: Int, track: TrackInfo?) {
        subtitleSelectionGeneration++
        pickedSubtitleId = id
        pickedSubtitleMatch = track?.let { MpvTrackMatch(it.title, it.lang, it.external) }
    }

    fun recordExternalSubtitle(path: String, title: String?, clearPickedSubtitle: Boolean = false) {
        val entry = MpvExternalSubtitleEntry(path, title)
        if (entry !in externalSubtitles) {
            externalSubtitles.add(entry)
        }
        if (clearPickedSubtitle && pickedSubtitleId != null) {
            subtitleSelectionGeneration++
            pickedSubtitleId = null
            pickedSubtitleMatch = null
        }
    }

    fun onNewFileLoad() {
        pickedAudioId = null
        pickedAudioMatch = null
        pickedSubtitleId = null
        pickedSubtitleMatch = null
        externalSubtitles.clear()
        pendingSnapshot = null
    }

    fun captureForReinit(sourceUrl: String?): MpvTrackRestoreSnapshot? {
        if (pickedAudioId == null && pickedSubtitleId == null && externalSubtitles.isEmpty()) return null
        val snapshot = MpvTrackRestoreSnapshot(
            sourceUrl = sourceUrl,
            audioId = pickedAudioId,
            audioMatch = pickedAudioMatch,
            audioSelectionGeneration = audioSelectionGeneration,
            subtitleId = pickedSubtitleId,
            subtitleMatch = pickedSubtitleMatch,
            subtitleSelectionGeneration = subtitleSelectionGeneration,
            externalSubtitles = externalSubtitles.toList(),
        )
        pendingSnapshot = snapshot
        return snapshot
    }

    fun nextRestoreActions(
        currentUrl: String?,
        tracks: TrackList,
        maxAttempts: Int = 5,
        onLog: (String, LogLevel) -> Unit = { _, _ -> },
    ): MpvTrackRestoreActions {
        val snapshot = pendingSnapshot ?: return MpvTrackRestoreActions()
        if (snapshot.sourceUrl != currentUrl) {
            pendingSnapshot = null
            return MpvTrackRestoreActions()
        }
        snapshot.attempts++
        val externalToAdd = if (!snapshot.externalReadded) {
            snapshot.externalReadded = true
            snapshot.externalSubtitles
        } else {
            emptyList()
        }
        var audioToApply: Int? = null
        if (!snapshot.audioRestored) {
            val target = snapshot.audioId
            if (target == null) {
                snapshot.audioRestored = true
            } else if (audioSelectionGeneration != snapshot.audioSelectionGeneration) {
                onLog("reinit 期间用户已改音轨, 放弃快照重放 aid=$target", LogLevel.INFO)
                snapshot.audioRestored = true
            } else {
                val found = tracks.audio.firstOrNull { it.id == target }
                    ?: snapshot.audioMatch?.let { match ->
                        tracks.audio.firstOrNull {
                            it.external == match.external && it.title == match.title && it.lang == match.lang
                        }
                    }
                if (found != null) {
                    pickedAudioId = found.id
                    pickedAudioMatch = MpvTrackMatch(found.title, found.lang, found.external)
                    audioToApply = found.id
                    snapshot.audioRestored = true
                } else if (tracks.audio.isNotEmpty() || snapshot.attempts >= maxAttempts) {
                    onLog("reinit 未匹配到音轨 aid=$target, 保留 mpv 默认", LogLevel.WARN)
                    snapshot.audioRestored = true
                }
            }
        }
        var subtitleToApply: Int? = null
        if (!snapshot.subtitleRestored) {
            val target = snapshot.subtitleId
            when {
                target == null -> snapshot.subtitleRestored = true
                subtitleSelectionGeneration != snapshot.subtitleSelectionGeneration -> {
                    onLog("reinit 期间用户已改字幕轨, 放弃快照重放 sid=$target", LogLevel.INFO)
                    snapshot.subtitleRestored = true
                }
                target == 0 -> {
                    pickedSubtitleId = 0
                    pickedSubtitleMatch = null
                    subtitleToApply = 0
                    snapshot.subtitleRestored = true
                }
                else -> {
                    val found = tracks.subtitle.firstOrNull { it.id == target }
                        ?: snapshot.subtitleMatch?.let { match ->
                            tracks.subtitle.firstOrNull {
                                it.external == match.external && it.title == match.title && it.lang == match.lang
                            }
                        }
                    if (found != null) {
                        pickedSubtitleId = found.id
                        pickedSubtitleMatch = MpvTrackMatch(found.title, found.lang, found.external)
                        subtitleToApply = found.id
                        snapshot.subtitleRestored = true
                    } else if (snapshot.attempts >= maxAttempts) {
                        onLog("reinit 未匹配到字幕轨 sid=$target, 保留 mpv 默认", LogLevel.WARN)
                        snapshot.subtitleRestored = true
                    }
                }
            }
        }
        if (snapshot.audioRestored && snapshot.subtitleRestored) {
            pendingSnapshot = null
        }
        return MpvTrackRestoreActions(
            externalSubtitlesToAdd = externalToAdd,
            audioTrackIdToApply = audioToApply,
            subtitleTrackIdToApply = subtitleToApply,
        )
    }
}
