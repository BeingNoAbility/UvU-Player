package io.github.beingnoability.uvuplayer.platform

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Display
import android.view.WindowManager

/**
 * 显示器与硬件解码能力快照（用于 Media3 HDR/DV 路由、P7->8.1 转换及非 DV 设备 DV5 兼容核路由）。
 */
data class DisplayHdrCapabilities(
    val supportsHdr10: Boolean = false,
    val supportsHlg: Boolean = false,
    val supportsDolbyVisionDisplay: Boolean = false,
    val supportedDvProfiles: Set<Int> = emptySet(),
    val hwSupportedVideoMimeTypes: Set<String> = DEFAULT_HW_VIDEO_MIMES,
) {
    val supportsAnyHdr: Boolean
        get() = supportsHdr10 || supportsHlg || supportsDolbyVisionDisplay

    /** 硬件层具备可用的杜比视界解码器（注意：部分电视 SurfaceFlinger 不上报 wide color，但 OMX.MS.DOLBY_VISION 硬件管线支持直出）。 */
    val hasDolbyVisionDecoder: Boolean
        get() = supportedDvProfiles.isNotEmpty()

    fun supportsDvProfile(profile: Int): Boolean = profile in supportedDvProfiles

    val canDecodeDv5Hardware: Boolean get() = supportsDolbyVisionDisplay && (5 in supportedDvProfiles)
    val canDecodeDv7Hardware: Boolean get() = supportsDolbyVisionDisplay && (7 in supportedDvProfiles)
    val canDecodeDv81Hardware: Boolean get() = supportsDolbyVisionDisplay && (8 in supportedDvProfiles)

    fun supportsHardwareVideo(mimeType: String): Boolean =
        mimeType.lowercase() in hwSupportedVideoMimeTypes

    companion object {
        val DEFAULT_HW_VIDEO_MIMES = setOf(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            MediaFormat.MIMETYPE_VIDEO_HEVC,
            MediaFormat.MIMETYPE_VIDEO_VP9,
        )
    }
}

/**
 * 平台显示、解码与内存能力接口（供播放引擎与纯 JVM 契约测试注入）。
 */
interface PlatformInfo {
    /** 设备是否支持任意 HDR 输出。 */
    val supportsHdr: Boolean

    /**
     * 是否为内存/地址空间受限设备（覆盖 32 位进程、<=3.2GB RAM 电视及 Android Go 低内存设备），
     * 用于收紧 Media3/MPV 预读缓存与 libass 720p/24MB 上限。
     */
    val isConstrainedMemoryDevice: Boolean get() = isLowRamDevice

    /** 兼容旧属性名，语义与 [isConstrainedMemoryDevice] 对齐。 */
    val isLowRamDevice: Boolean get() = false

    /** 精细显示 HDR 与硬件解码能力快照。 */
    val hdrCapabilities: DisplayHdrCapabilities
        get() = DisplayHdrCapabilities(supportsHdr10 = supportsHdr)
}

/**
 * Android 平台显示、硬件解码与内存能力实现。
 */
class AndroidPlatformInfo(private val context: Context) : PlatformInfo {

    private val cachedConstrainedMemory: Boolean by lazy {
        val is32BitProcess = runCatching { !Process.is64Bit() }.getOrDefault(false)
        val (lowRam, totalMem) = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching (false to 0L)
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            am.isLowRamDevice to memInfo.totalMem
        }.getOrDefault(false to 0L)
        isConstrainedMemory(
            is64BitProcess = !is32BitProcess,
            isLowRamDevice = lowRam,
            totalMemBytes = totalMem,
        )
    }

    private val cachedHdrCapabilities: DisplayHdrCapabilities by lazy {
        probeDisplayAndCodecCapabilities()
    }

    override val isConstrainedMemoryDevice: Boolean
        get() = cachedConstrainedMemory

    override val isLowRamDevice: Boolean
        get() = cachedConstrainedMemory

    override val hdrCapabilities: DisplayHdrCapabilities
        get() = cachedHdrCapabilities

    override val supportsHdr: Boolean
        get() = cachedHdrCapabilities.supportsAnyHdr

    @Suppress("DEPRECATION")
    private fun probeDisplayAndCodecCapabilities(): DisplayHdrCapabilities {
        var hdr10 = false
        var hlg = false
        var dvDisplay = false

        runCatching {
            val display = if (Build.VERSION.SDK_INT >= 30) {
                runCatching { context.display }.getOrNull()
            } else {
                null
            } ?: (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay

            val types = display?.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
            for (t in types) {
                when (t) {
                    Display.HdrCapabilities.HDR_TYPE_HDR10,
                    Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS,
                    -> hdr10 = true
                    Display.HdrCapabilities.HDR_TYPE_HLG -> hlg = true
                    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> dvDisplay = true
                }
            }
            if (!hdr10 && !hlg && !dvDisplay && display?.isHdr == true) {
                hdr10 = true
            }
        }

        val dvProfiles = LinkedHashSet<Int>()
        val dvCodecNames = ArrayList<String>()
        val hwVideoMimes = LinkedHashSet<String>()
        runCatching {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in codecs) {
                if (info.isEncoder) continue
                if (isSoftwareOnlyCodec(info)) continue
                for (rawType in info.supportedTypes) {
                    val mime = rawType.lowercase()
                    if (mime.startsWith("video/")) {
                        hwVideoMimes += mime
                    }
                    if (mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) {
                        dvCodecNames += info.name
                        val caps = runCatching { info.getCapabilitiesForType(rawType) }.getOrNull()
                        val levels = caps?.profileLevels ?: emptyArray()
                        if (levels.isEmpty()) {
                            // 某些电视 OMX.MS.DOLBY_VISION.* 不报 profileLevels，按解码器名识别常见 profile
                            dvProfiles += inferDolbyVisionProfilesFromCodecName(info.name)
                        } else {
                            for (pl in levels) {
                                mapDolbyVisionProfile(pl.profile)?.let { dvProfiles += it }
                            }
                        }
                    }
                }
            }
        }

        val isTvDevice = runCatching {
            val uiMode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
            uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                @Suppress("DEPRECATION") context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        }.getOrDefault(false)

        // 仅针对联发科/MStar 集成式电视（如 MT5879 的 OMX.MS.DOLBY_VISION 硬件视频平面）放行缺失 HDR_TYPE_DOLBY_VISION；
        // 避免外接非 DV 显示器的电视盒子或非 DV 屏手机因 SoC 暴露 DV 解码器而误判为 DV 显示器。
        val effectiveDvDisplay = resolveEffectiveDvDisplay(
            dvDisplayReported = dvDisplay,
            isTvDevice = isTvDevice,
            dvCodecNames = dvCodecNames,
        )
        return DisplayHdrCapabilities(
            supportsHdr10 = hdr10,
            supportsHlg = hlg,
            supportsDolbyVisionDisplay = effectiveDvDisplay,
            supportedDvProfiles = dvProfiles,
            hwSupportedVideoMimeTypes = hwVideoMimes.ifEmpty { DisplayHdrCapabilities.DEFAULT_HW_VIDEO_MIMES },
        )
    }

    internal companion object {
        const val CONSTRAINED_RAM_THRESHOLD_BYTES = 3_400_000_000L

        internal fun resolveEffectiveDvDisplay(
            dvDisplayReported: Boolean,
            isTvDevice: Boolean,
            dvCodecNames: Collection<String>,
        ): Boolean {
            if (dvDisplayReported) return true
            if (!isTvDevice) return false
            return dvCodecNames.any { it.lowercase().startsWith("omx.ms.dolby_vision") }
        }

        fun isConstrainedMemory(
            is64BitProcess: Boolean,
            isLowRamDevice: Boolean,
            totalMemBytes: Long,
        ): Boolean {
            if (!is64BitProcess) return true
            if (isLowRamDevice) return true
            return totalMemBytes in 1L..CONSTRAINED_RAM_THRESHOLD_BYTES
        }

        fun inferDolbyVisionProfilesFromCodecName(codecName: String): Set<Int> {
            val upper = codecName.uppercase()
            val out = LinkedHashSet<Int>()
            if ("STN" in upper) out += 5
            if ("DTR" in upper || "DTH" in upper || "DTB" in upper) out += 7
            if ("ST." in upper || upper.endsWith("DOLBY_VISION.DECODER")) out += 8
            if ("DVAV1" in upper) out += 10
            if (out.isEmpty()) {
                out += 5
                out += 8
            }
            return out
        }

        fun isSoftwareOnlyCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= 29) {
                if (info.isSoftwareOnly) return true
                if (info.isHardwareAccelerated) return false
            }
            return isSoftwareOnlyCodecName(info.name)
        }

        fun isSoftwareOnlyCodecName(codecName: String): Boolean {
            val lower = codecName.lowercase()
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.contains(".sw.") ||
                lower.startsWith("omx.ffmpeg.")
        }

        fun mapDolbyVisionProfile(profile: Int): Int? = when (profile) {
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn -> 5
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtr,
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb,
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDth,
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDer,
            -> 7
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt -> 8
            MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavSe -> 9
            else -> if (Build.VERSION.SDK_INT >= 33 &&
                profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvav110
            ) {
                10
            } else {
                null
            }
        }
    }
}
