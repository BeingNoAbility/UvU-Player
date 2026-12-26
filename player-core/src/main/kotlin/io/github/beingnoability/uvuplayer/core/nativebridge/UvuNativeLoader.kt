package io.github.beingnoability.uvuplayer.core.nativebridge

import android.util.Log

/**
 * 零重复原生库按子系统惰性拓扑预加载器：
 * - 严格按 `DT_NEEDED` 依赖拓扑序从 Kotlin 调 `System.loadLibrary()`，再由 C 层 `dlopen(..., RTLD_NOW | RTLD_NOLOAD)` 复用，
 *   彻底杜绝旧版 Android linker 命名空间跨库解析失败，且 95% 纯 Media3 + 非 ASS 播放路径绝不加载 `libmpv.so`。
 * - 绝不调用 `dlclose()`。
 */
internal object UvuNativeLoader {
    private const val TAG = "UvUNativeLoader"

    @Volatile private var bridgeLoaded = false
    @Volatile private var ffmpegAudioLoaded = false
    @Volatile private var libAssLoaded = false
    @Volatile private var libDoviLoaded = false
    @Volatile private var mpvLoaded = false

    private val lock = Any()

    /** 仅加载纯 C11 桥接库 `libuvu_media3_bridge.so`（立体声下混等纯 DSP 不依赖 libmpv/FFmpeg）。 */
    fun ensureBridgeLoaded(): Boolean {
        if (bridgeLoaded) return true
        return synchronized(lock) {
            if (bridgeLoaded) return@synchronized true
            val ok = loadChain("uvu_media3_bridge")
            if (ok) {
                bridgeLoaded = true
            }
            ok
        }
    }

    /** 加载 FFmpeg 9.0.2 音频解码/重采样所需最小集合（不含 libmpv / libavformat / libavfilter）。 */
    fun ensureFfmpegAudioLoaded(): Boolean {
        if (ffmpegAudioLoaded) return true
        return synchronized(lock) {
            if (ffmpegAudioLoaded) return@synchronized true
            val ok = loadChain(
                "avutil",
                "swresample",
                "avcodec",
                "uvu_media3_bridge",
            )
            if (ok) {
                bridgeLoaded = true
                ffmpegAudioLoaded = true
            }
            ok
        }
    }

    /** 按需加载内嵌于 `libmpv.so` 的 `libass` 符号链（仅在存在 ASS/SRT/VTT 字幕或启用兼容内核时触发）。 */
    fun ensureLibAssLoaded(): Boolean {
        if (libAssLoaded) return true
        return synchronized(lock) {
            if (libAssLoaded) return@synchronized true
            val ok = loadChain(
                "c++_shared",
                "avutil",
                "swresample",
                "swscale",
                "avcodec",
                "avformat",
                "avfilter",
                "avdevice",
                "mpv",
                "uvu_media3_bridge",
            )
            if (ok) {
                bridgeLoaded = true
                ffmpegAudioLoaded = true
                libAssLoaded = true
            }
            ok
        }
    }

    /** 按需加载 MIT `libdovi.so`（仅在探测到 Dolby Vision Profile 7 且设备支持 DV 8.1 时触发）。 */
    fun ensureLibDoviLoaded(): Boolean {
        if (libDoviLoaded) return true
        return synchronized(lock) {
            if (libDoviLoaded) return@synchronized true
            val ok = loadChain(
                "dovi",
                "uvu_media3_bridge",
            )
            if (ok) {
                bridgeLoaded = true
                libDoviLoaded = true
            }
            ok
        }
    }

    /** 按需加载瘦身版兼容内核 `libmpv.so` + `libplayer.so`。 */
    fun ensureMpvLoaded(): Boolean {
        if (mpvLoaded) return true
        return synchronized(lock) {
            if (mpvLoaded) return@synchronized true
            val ok = loadChain(
                "c++_shared",
                "avutil",
                "swresample",
                "swscale",
                "avcodec",
                "avformat",
                "avfilter",
                "avdevice",
                "mpv",
                "player",
            )
            if (ok) {
                mpvLoaded = true
            }
            ok
        }
    }

    private fun loadChain(vararg names: String): Boolean {
        for (name in names) {
            try {
                System.loadLibrary(name)
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load native library lib$name.so: ${e.message}")
                return false
            }
        }
        return true
    }
}
