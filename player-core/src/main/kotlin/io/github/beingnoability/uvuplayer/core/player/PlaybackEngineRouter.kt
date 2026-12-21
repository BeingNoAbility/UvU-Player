package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities

internal data class PlaybackRouteDecision(
    val engineKind: PlaybackEngineKind,
    val mpvProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW,
    val reason: String,
)

/**
 * 确定性播前双核路由器（纯函数，100% JVM 单测覆盖）：
 * - 默认 `AUTO` 策略将 ~95%+ 媒体（4K HDR10 / HLG / DV 8.1 / DV 7→8.1 / 硬件支持的 DV5 / ASS·PGS·VobSub·SRT / 全音频）
 *   路由至 `Media3PlayerEngine` 零拷贝硬解直出；
 * - 仅将 Media3 无法硬件闭环的 ~3–5% 硬骨头（非 DV 设备 DV5、H.264 Hi10P、VC-1/RealVideo、无硬解 AV1、
 *   RMVB/WMV/ASF/FLV、有序章节/片段链接 MKV）路由至瘦身版内置 `MpvPlayerEngine`。
 */
internal object PlaybackEngineRouter {

    fun decide(
        preference: EnginePreference,
        probe: ContainerProbeResult,
        hdrCaps: DisplayHdrCapabilities,
        displayName: String = "",
    ): PlaybackRouteDecision {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val needsDv5Tonemap = probe.dolbyVisionProfile == 5 && !hdrCaps.canDecodeDv5Hardware

        when (preference) {
            EnginePreference.MPV -> {
                val profile = if (needsDv5Tonemap) MpvLaunchProfile.DV5_TONEMAP else MpvLaunchProfile.COMPAT_SW
                return PlaybackRouteDecision(PlaybackEngineKind.MPV, profile, "用户偏好强制使用兼容内核 (MPV)")
            }
            EnginePreference.MEDIA3 -> {
                return PlaybackRouteDecision(PlaybackEngineKind.MEDIA3, MpvLaunchProfile.COMPAT_SW, "用户偏好强制使用 Media3")
            }
            EnginePreference.AUTO -> Unit
        }

        // 1. 非杜比视界设备上的 DV Profile 5：必须走 libplacebo MMR 色彩重塑（避免绿紫偏色）
        if (needsDv5Tonemap) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.DV5_TONEMAP,
                reason = "非杜比视界设备播放 DV Profile 5，启用 libplacebo 重塑",
            )
        }

        // 2. H.264 10-bit (Hi10P)：Android 手机/电视 MediaCodec 普遍不支持
        if (probe.isHi10P) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "H.264 10-bit (Hi10P) 路由至兼容内核软解",
            )
        }

        // 3. VC-1 / RealVideo
        if (probe.isVc1OrRealVideo) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "VC-1 / RealVideo 路由至兼容内核",
            )
        }

        // 4. 无硬件 AV1 解码器的老设备播放 AV1（dav1d in libmpv 高效多线程软解）
        if (probe.isAv1 && !hdrCaps.supportsHardwareVideo("video/av01")) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "设备无 AV1 硬解，路由至兼容内核 dav1d 软解",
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
                reason = "传统容器 (${probe.containerKind}) 路由至兼容内核",
            )
        }

        // 6. 有序章节 / 多片段外部链接 MKV（经典 BDrip OP/ED 外链）
        if (probe.hasOrderedChapters || probe.hasSegmentLinking) {
            return PlaybackRouteDecision(
                engineKind = PlaybackEngineKind.MPV,
                mpvProfile = MpvLaunchProfile.COMPAT_SW,
                reason = "有序章节 / 片段链接 MKV 路由至兼容内核",
            )
        }

        return PlaybackRouteDecision(
            engineKind = PlaybackEngineKind.MEDIA3,
            mpvProfile = MpvLaunchProfile.COMPAT_SW,
            reason = "Media3 零拷贝硬解主路径",
        )
    }

    private val LEGACY_MPV_ONLY_EXTENSIONS = setOf("rmvb", "rm", "wmv", "asf", "flv")
}
