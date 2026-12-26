package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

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

    /** 白名单归一化 mpv 日志级别：默认关闭诊断日志时恒返回 `"no"`（严格阻断默认 Release 原始 logcat 泄漏）。 */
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
        add("audio-channels" to resolveAudioChannelsOption(config.stereoDownmixMode))
        add("audio-normalize-downmix" to if (config.stereoDownmixMode == StereoDownmixMode.OFF) "no" else "yes")
        add("audio-swresample-o" to resolveAudioSwresampleOption(config.stereoDownmixMode))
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

    internal fun resolveAudioChannelsOption(mode: StereoDownmixMode): String = when (mode) {
        StereoDownmixMode.OFF -> "7.1,5.1,stereo"
        StereoDownmixMode.STANDARD,
        StereoDownmixMode.DIALOGUE_BOOST,
        -> "stereo"
    }

    /**
     * 通过 libmpv 内置 libswresample (`audio-swresample-o`) 原生完成 5.1/6.1/7.1 → 2.0 下混系数配置，
     * 不依赖 Android libmpv (`--disable-filters`) 未编译的 libavfilter `pan` 滤镜；
     * 2.0 输入不触发 rematrix 保持 0 dB 透明，HDMI `spdif` 直通自动旁路。
     */
    internal fun resolveAudioSwresampleOption(mode: StereoDownmixMode): String = when (mode) {
        StereoDownmixMode.OFF -> ""
        StereoDownmixMode.STANDARD -> "lfe_mix_level=0"
        StereoDownmixMode.DIALOGUE_BOOST -> "center_mix_level=1.345,surround_mix_level=0.603,lfe_mix_level=0"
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
        if (previousConfig == null || previousConfig.stereoDownmixMode != config.stereoDownmixMode) {
            add("audio-channels" to resolveAudioChannelsOption(config.stereoDownmixMode))
            add("audio-normalize-downmix" to if (config.stereoDownmixMode == StereoDownmixMode.OFF) "no" else "yes")
            add("audio-swresample-o" to resolveAudioSwresampleOption(config.stereoDownmixMode))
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

/** Maps libmpv `eventEndFile` negative error codes to localized user-facing messages. */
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

internal fun formatMpvCreateError(context: Context?, reason: String?): String = if (reason == null) {
    context?.localizedStringOrFallback(
        R.string.player_err_mpv_create_null,
        "Failed to create compatibility engine (MPVLib.create returned null)",
    ) ?: "Failed to create compatibility engine (MPVLib.create returned null)"
} else {
    context?.localizedStringOrFallback(
        R.string.player_err_mpv_create_failed,
        "Failed to create compatibility engine: $reason",
        reason,
    ) ?: "Failed to create compatibility engine: $reason"
}

internal fun formatMpvInitError(context: Context?, reason: String): String =
    context?.localizedStringOrFallback(
        R.string.player_err_mpv_init_failed,
        "Compatibility engine initialization failed: $reason",
        reason,
    ) ?: "Compatibility engine initialization failed: $reason"

internal fun formatMpvNotInitializedError(context: Context?): String =
    context?.localizedStringOrFallback(
        R.string.player_err_mpv_not_initialized,
        "Compatibility engine is not initialized",
    ) ?: "Compatibility engine is not initialized"

internal fun formatMpvLoadFailedError(context: Context?, reason: String): String =
    context?.localizedStringOrFallback(
        R.string.player_err_mpv_load_failed,
        "Load failed: $reason",
        reason,
    ) ?: "Load failed: $reason"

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
        return state.mapNotNull {
            if (it.generation == targetGeneration) it.terminalStatus else null
        }.first()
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

internal fun drainPendingUserCommandsOnShutdown(commands: kotlinx.coroutines.channels.Channel<EngineCmd.User>) {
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
