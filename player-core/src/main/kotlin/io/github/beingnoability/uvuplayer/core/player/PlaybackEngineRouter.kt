package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities

internal data class PlaybackRouteDecision(
    val engineKind: PlaybackEngineKind,
    val mpvProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW,
    val reason: String,
    val reasonCode: String = "primary",
)

/**
 * 确定性播前双核路由器（纯函数，100% JVM 单测覆盖）：
 * - 默认 `AUTO` 策略将 ~95%+ 媒体（4K HDR10 / HLG / DV 8.1 / DV 7→8.1 / 硬件支持的 DV5 / ASS·PGS·VobSub·SRT / 全音频）
 *   路由至 `Media3PlayerEngine` 零拷贝硬解直出；
 * - 仅将 Media3 无法硬件闭环的 ~3–5% 硬骨头（非 DV 设备 DV5、H.264 Hi10P、VC-1/RealVideo、无硬解 AV1、
 *   RMVB/WMV/ASF/FLV、有序章节/片段链接 MKV）路由至瘦身版内置 `MpvPlayerEngine`。
 */
internal object PlaybackEngineRouter {

    fun isAdaptiveStreamingMedia(urlOrPath: String, displayName: String = ""): Boolean {
        val urlExt = urlOrPath.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        val nameExt = displayName.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        return urlExt in ADAPTIVE_STREAM_EXTENSIONS || nameExt in ADAPTIVE_STREAM_EXTENSIONS
    }

    fun decide(
        preference: EnginePreference,
        probe: ContainerProbeResult,
        hdrCaps: DisplayHdrCapabilities,
        displayName: String = "",
        urlOrPath: String = "",
        hasExternalAudio: Boolean = false,
    ): PlaybackRouteDecision {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val needsDv5Tonemap = probe.dolbyVisionProfile == 5 && !hdrCaps.canDecodeDv5Hardware

        when (preference) {
            EnginePreference.MPV -> {
                val profile = if (needsDv5Tonemap) MpvLaunchProfile.DV5_TONEMAP else MpvLaunchProfile.COMPAT_SW
                return PlaybackRouteDecision(PlaybackEngineKind.MPV, profile, "User preference forces compatibility engine (MPV)")
            }
            EnginePreference.MEDIA3 -> {
                return PlaybackRouteDecision(PlaybackEngineKind.MEDIA3, MpvLaunchProfile.COMPAT_SW, "User preference forces Media3")
            }
            EnginePreference.AUTO -> Unit
        }

        // 0. HLS / DASH 自适应流媒体直路由至 Media3（无需二进制容器探测）
        if (isAdaptiveStreamingMedia(urlOrPath, displayName)) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MEDIA3,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "HLS/DASH adaptive stream routed directly to Media3 primary engine",
                reasonCode = "adaptive_hls_dash",
            )
        }

        // 1. 非杜比视界设备上的 DV Profile 5：必须走 libplacebo MMR 色彩重塑（避免绿紫偏色）
        if (needsDv5Tonemap) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.DV5_TONEMAP,
                reason = "DV Profile 5 on non-Dolby Vision device; enabling libplacebo tone mapping",
                reasonCode = "dv5_tonemap",
            )
        }

        // 2. H.264 10-bit (Hi10P)：Android 手机/电视 MediaCodec 普遍不支持
        if (probe.isHi10P) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "H.264 10-bit (Hi10P) routed to compatibility software decoder",
                reasonCode = "hi10p",
            )
        }

        // 3. VC-1 / RealVideo
        if (probe.isVc1OrRealVideo) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "VC-1 / RealVideo routed to compatibility engine",
                reasonCode = "vc1_realvideo",
            )
        }

        // 4. 无硬件 AV1 解码器的老设备播放 AV1（dav1d in libmpv 高效多线程软解）
        if (probe.isAv1 && !hdrCaps.supportsHardwareVideo("video/av01")) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "No hardware AV1 decoder; routed to compatibility engine (dav1d)",
                reasonCode = "av1_sw",
            )
        }

        // 5. 老旧/非标准容器：RMVB / WMV / ASF / FLV
        if (probe.containerKind == ProbedContainerKind.RMVB ||
            probe.containerKind == ProbedContainerKind.ASF_WMV ||
            probe.containerKind == ProbedContainerKind.FLV ||
            ext in LEGACY_MPV_ONLY_EXTENSIONS
        ) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "Legacy container (${probe.containerKind}) routed to compatibility engine",
                reasonCode = "legacy_container",
            )
        }

        // 6. 有序章节 / 多片段外部链接 MKV（经典 BDrip OP/ED 外链）
        if (probe.hasOrderedChapters || probe.hasSegmentLinking) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "Ordered chapters / segment-linked MKV routed to compatibility engine",
                reasonCode = "ordered_chapters",
            )
        }

        // 7. MKV 存在音轨但全轨均不在 Media3 MatroskaExtractor 支持白名单内（且无调用方外挂音轨）
        if (probe.hasUnsupportedAudioOnly && !hasExternalAudio) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "Matroska audio tracks unsupported by Media3 extractor; routed to compatibility engine",
                reasonCode = "unsupported_audio",
            )
        }

        return PlaybackRouteDecision(
            engineKind = PlaybackEngineKind.MEDIA3,
            mpvProfile = MpvLaunchProfile.COMPAT_SW,
            reason = "Media3 zero-copy hardware decoding primary path",
            reasonCode = "primary",
        )
    }

    private val LEGACY_MPV_ONLY_EXTENSIONS = setOf("rmvb", "rm", "wmv", "asf", "flv")
    private val ADAPTIVE_STREAM_EXTENSIONS = setOf("m3u8", "mpd")
}
