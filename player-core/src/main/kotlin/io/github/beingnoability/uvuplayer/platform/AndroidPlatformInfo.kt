package io.github.beingnoability.uvuplayer.platform

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.view.WindowManager

/**
 * 平台显示与内存能力接口（供 [io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine] 与纯 JVM 契约测试注入）。
 */
interface PlatformInfo {
    /** 设备是否支持 HDR（用于 HdrMode.AUTO 决策）。 */
    val supportsHdr: Boolean

    /** 是否为低内存设备（用于限制 4K 预读缓存上限，防 OOM）。 */
    val isLowRamDevice: Boolean get() = false
}

/**
 * Android 平台显示与内存能力实现。提供 HDR 能力检测（用于 HdrMode.AUTO 决策）及低内存判定。
 */
class AndroidPlatformInfo(private val context: Context) : PlatformInfo {

    @Suppress("DEPRECATION") // WindowManager.defaultDisplay API30 deprecated, minSdk 26 需兼容
    override val supportsHdr: Boolean
        get() {
            // Display.isHdr() API26+ 可用(minSdk=26), 返回 display 是否支持任意 HDR 类型。
            if (Build.VERSION.SDK_INT < 26) return false
            return runCatching {
                val display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                    .defaultDisplay
                display?.isHdr == true
            }.getOrDefault(false)
        }

    override val isLowRamDevice: Boolean
        get() = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.isLowRamDevice == true
        }.getOrDefault(false)
}
