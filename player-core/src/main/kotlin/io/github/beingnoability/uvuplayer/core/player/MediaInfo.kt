package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback

/** 媒体技术信息。FILE_LOADED 后拉一次快照(大部分字段不变), HDR/解码器实时 observe。 */
data class MediaInfo(
    val title: String? = null,
    val filePath: String? = null,
    val containerFormat: String? = null,       // mp4/mkv/...
    val videoCodec: String? = null,            // h264/hevc/av1/...
    val audioCodec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val videoBitrate: Int = 0,                 // bps
    val audioBitrate: Int = 0,
    val audioSampleRate: Int = 0,
    val audioChannels: Int = 0,
    val durationMs: Long = 0,
    val hdrInfo: HdrInfo? = null,
    val hwdecCurrent: String? = null,          // 实际解码器("no"=软解)
    val requestedHwdec: String? = null,        // 用户请求的 hwdec(区分"选了直出实际软解")
    val effectiveHwdec: String? = null,        // 桌面实际提交给 mpv 的 copy-back 模式
    val vo: String? = null,                    // 视频输出渲染器("SurfaceView" / "gpu" / "gpu-next")
    val gpuApi: String? = null,                // 图形 API("hwc"/"opengl"/"vulkan")
    val rotation: Int = 0,                     // 视频旋转 metadata(0/90/180/270, 顺时针)
    val pixelWidthHeightRatio: Float = 1.0f,   // SAR (Sample Aspect Ratio)，用于非方像素精准画面比例
    val engineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    val decoderName: String? = null,           // 实际视频解码器名（如 OMX.MS.HEVC.Decoder）
    val isHardwareDecoded: Boolean = true,
    val audioPassthroughActive: Boolean = false,
)

/** HDR 信息。从 video-params/gamma + primaries + colormatrix + dolby-vision-profile 检测。 */
data class HdrInfo(
    val isHDR: Boolean,
    val gamma: String? = null,             // "pq"/"hlg"/"bt.1886"/...
    val primaries: String? = null,         // "bt.2020"/"bt.709"/...
    val maxCll: Double = 0.0,              // 内容峰值亮度 nits
    val colormatrix: String? = null,       // "dolbyvision"/"bt.2020-ncl"/...
    val dolbyVisionProfile: Int? = null,   // 5 / 7 / 8 / ...
) {
    val isDolbyVision: Boolean
        get() = colormatrix.equals("dolbyvision", ignoreCase = true) || dolbyVisionProfile != null

    val isDolbyVisionProfile5: Boolean
        get() = dolbyVisionProfile == 5 ||
            (colormatrix.equals("dolbyvision", ignoreCase = true) && dolbyVisionProfile == null)

    val displayBadgeLabel: String
        get() = when {
            isDolbyVision && dolbyVisionProfile != null -> "Dolby Vision (Profile $dolbyVisionProfile)"
            isDolbyVision -> "Dolby Vision"
            gamma.equals("pq", ignoreCase = true) -> "HDR10"
            gamma.equals("hlg", ignoreCase = true) -> "HLG"
            else -> "HDR"
        }

    fun resolveDisplayBadgeLabel(context: Context): String = when {
        isDolbyVision && dolbyVisionProfile != null -> context.localizedStringOrFallback(
            R.string.player_hdr_dv_profile,
            "Dolby Vision (Profile $dolbyVisionProfile)",
            dolbyVisionProfile,
        )
        isDolbyVision -> context.localizedStringOrFallback(
            R.string.player_hdr_dv,
            "Dolby Vision",
        )
        gamma.equals("pq", ignoreCase = true) -> "HDR10"
        gamma.equals("hlg", ignoreCase = true) -> "HLG"
        else -> "HDR"
    }

    val compactBadgeLabel: String
        get() = when {
            isDolbyVision -> "DV"
            gamma.equals("hlg", ignoreCase = true) -> "HLG"
            else -> "HDR"
        }
}

/** MKV / MP4 内封章节条目。 */
data class ChapterInfo(
    val index: Int,
    val title: String,
    val timeMs: Long,
)

/** 画面比例与铺满填充模式。 */
enum class VideoAspectMode(@param:StringRes val labelRes: Int) {
    FIT(R.string.player_aspect_fit),
    FILL(R.string.player_aspect_fill),
    STRETCH(R.string.player_aspect_stretch),
    RATIO_16_9(R.string.player_aspect_16_9),
    RATIO_4_3(R.string.player_aspect_4_3);

    fun fallbackLabel(): String = when (this) {
        FIT -> "Fit"
        FILL -> "Fill"
        STRETCH -> "Stretch"
        RATIO_16_9 -> "16:9"
        RATIO_4_3 -> "4:3"
    }
}
