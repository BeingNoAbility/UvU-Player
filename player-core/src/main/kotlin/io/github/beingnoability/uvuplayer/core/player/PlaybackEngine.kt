package io.github.beingnoability.uvuplayer.core.player

import android.view.Surface
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** 播放引擎内核标识。 */
enum class PlaybackEngineKind(val displayName: String) {
    MEDIA3("Media3"),
    MPV("MPV"),
}

/** 用户播放引擎偏好。 */
enum class EnginePreference(@param:StringRes val labelRes: Int) {
    AUTO(R.string.enum_engine_auto),
    MEDIA3(R.string.enum_engine_media3),
    MPV(R.string.enum_engine_mpv),
}

/** HDMI 音频直通策略。 */
enum class AudioPassthroughMode(@param:StringRes val labelRes: Int) {
    AUTO(R.string.enum_passthrough_auto),
    FORCE(R.string.enum_passthrough_force),
    OFF(R.string.enum_passthrough_off),
}

/** TV 端显示刷新率匹配策略（默认 SEAMLESS_ONLY 避免 HDMI 黑屏闪烁）。 */
enum class TvRefreshRateMode(@param:StringRes val labelRes: Int) {
    SEAMLESS_ONLY(R.string.enum_refresh_rate_seamless),
    ALWAYS(R.string.enum_refresh_rate_always),
    OFF(R.string.enum_refresh_rate_off),
}

/** 瘦身版 MPV 兼容核静态启动档位（零播中冷重建）。 */
enum class MpvLaunchProfile {
    /** 兼容/软解档：vo=gpu + bilinear + 无抖动，专吃 Hi10P / RMVB / WMV / ASF / FLV / 有序章节 MKV。 */
    COMPAT_SW,
    /** 非 DV 设备 DV Profile 5 色彩重塑档：vo=gpu-next + libplacebo MMR。 */
    DV5_TONEMAP,
}

/** 无锁帧时钟锚点（由 VideoFrameMetadataListener 写入，供 libass 与弹幕渲染线程精确插值）。 */
data class FrameClockAnchor(
    val presentationTimeUs: Long,
    val releaseTimeNs: Long,
    val speed: Float,
    val recordedMonoNs: Long,
)

/** 类型化字幕样式配置（取代原始 mpv 字符串透传）。 */
data class SubtitleStyleConfig(
    val font: String = "",
    val fontDir: String? = null,
    val scale: Float = 1.0f,
    val color: String = "#FFFFFFFF",
    val borderSize: Float = 2.0f,
    val bold: Boolean = false,
    val styleOverride: String = "no",
    val hdrBrightness: Float = 0.72f,
    /** 垂直位置 `0..100`（`100` = 贴底，`0` = 贴顶，与 `mpv` `sub-pos` 对齐）。 */
    val position: Int = 100,
    /** 是否启用半透明深色背景底框（`BorderStyle = 3` + 半透明 `OutlineColour` / `sub-back-color`）。 */
    val backgroundBox: Boolean = false,
    /** 副字幕垂直位置 `0..100`（`0` = 贴顶，`100` = 贴底，与 `mpv` `secondary-sub-pos` 对齐）。 */
    val secondaryPosition: Int = 0,
    /** 副字幕缩放比例（`0.5..1.5`，相对主字幕略小以保证层次清晰）。 */
    val secondaryScale: Float = 0.85f,
)

/** 外挂字幕加载描述（支持文本路径或随机读流，200MiB .sup 零整文件落盘）。 */
data class ExternalSubtitleSource(
    val displayName: String,
    val localPath: String? = null,
    val companionLocalPath: String? = null, // VobSub .sub 伴随路径（当 localPath 为 .idx 时）
    val byteSourceFactory: (() -> MediaByteSource)? = null,
    val companionByteSourceFactory: (() -> MediaByteSource)? = null,
    /** 解耦的规范化字幕扩展名（`ass`/`ssa`/`srt`/`vtt`/`sup`/`idx`/`sub`），确保零落盘流源不受 `displayName` 点号影响。 */
    val formatExtension: String? = null,
)

/** 播前外挂音轨描述（支持本地路径、SAF `content://` 与受控 HTTP(S) 远程音轨）。 */
data class ExternalAudioSource(
    val displayName: String,
    val uriOrPath: String,
    val contentUri: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val language: String? = null,
) {
    override fun toString(): String =
        "ExternalAudioSource(displayName=$displayName, hasContentUri=${contentUri != null}, headers=<redacted>)"
}

/** 技术面板实时状态快照。 */
data class LivePlaybackStats(
    val fps: Double? = null,
    val droppedFrames: Int? = null,
    val avSyncMs: Double? = null,
    val cacheSeconds: Double? = null,
    val cacheUsedBytes: Long? = null,
)

/** 统一播放媒体源描述（供 Media3PlayerEngine、MpvPlayerEngine 与播前路由器共用）。 */
data class PlaybackMediaSource(
    val url: String,
    val displayName: String,
    val sourceKind: MediaSourceKind,
    val headers: Map<String, String> = emptyMap(),
    val redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
    val contentUri: String? = null,
    val fileSizeBytes: Long? = null,
    val byteSessionFactory: PlaybackByteSessionFactory? = null,
    val siblingNamesInDir: List<String> = emptyList(),
    val siblingByteSourceOpener: ((fileName: String) -> MediaByteSource?)? = null,
    val mpvProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW,
    val probeResult: ContainerProbeResult? = null,
    val allowInsecureTls: Boolean = false,
    val externalAudioTracks: List<ExternalAudioSource> = emptyList(),
)

/**
 * 统一播放引擎 SPI（Media3PlayerEngine 主核与瘦身版 MpvPlayerEngine 兼容核共同实现）。
 */
interface PlaybackEngine : AutoCloseable {
    val engineKind: PlaybackEngineKind
    val kernelName: String

    val state: StateFlow<PlayerState>
    val position: StateFlow<Long>
    val mediaInfo: StateFlow<MediaInfo?>
    val tracks: StateFlow<TrackList>
    val chapters: StateFlow<List<ChapterInfo>>
    val surfaceAttached: StateFlow<Boolean>
    val userMessages: SharedFlow<String>
    val frameClockAnchor: StateFlow<FrameClockAnchor?>

    fun needsInit(): Boolean
    fun init(config: PlayerConfig)
    fun applyRuntimeConfig(config: PlayerConfig)

    fun attachSurface(surface: Surface)
    fun updateSurfaceSize(width: Int, height: Int)
    fun detachSurface()
    fun detachSurface(surface: Surface) = detachSurface()

    suspend fun beginSourceSwitch()
    fun releaseAsync(): Deferred<Unit>
    suspend fun releaseAndAwait() {
        releaseAsync().await()
    }

    fun load(source: PlaybackMediaSource)
    suspend fun awaitCurrentLoadTerminal(): PlaybackStatus
    suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean = true): Boolean
    fun play()
    fun pause()
    fun seekTo(positionMs: Long, exact: Boolean = true)
    fun setVolume(volume: Int)
    fun setMuted(muted: Boolean)
    fun setNightAudioDrc(enabled: Boolean) {}
    fun setStereoDownmixMode(mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) {}
    fun setRate(rate: Float)
    fun forceError(message: String)

    fun setAudioTrack(id: Int)
    fun setSubtitleTrack(id: Int)
    fun setVideoTrack(id: Int)
    fun addExternalSubtitle(
        source: ExternalSubtitleSource,
        selectImmediately: Boolean = true,
        silent: Boolean = false,
    )
    fun setSecondarySubtitle(source: ExternalSubtitleSource?) {}
    fun applySubtitleStyle(style: SubtitleStyleConfig)
    fun setSubtitleDelayMs(delayMs: Long)
    fun setAudioDelayMs(delayMs: Long)
    fun setVideoAspectMode(mode: VideoAspectMode)
    fun setVideoZoom(zoomFactor: Float)

    suspend fun readLiveStats(): LivePlaybackStats
}
