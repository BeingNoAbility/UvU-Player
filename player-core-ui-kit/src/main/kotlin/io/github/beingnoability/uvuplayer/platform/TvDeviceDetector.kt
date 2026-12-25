package io.github.beingnoability.uvuplayer.platform

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt

/** Android TV 10-Foot 基准逻辑宽度（标准 1080p@320dpi = 960x540dp）。 */
public const val TV_CANONICAL_WIDTH_DP: Float = 960f

public fun Context.isTvDevice(): Boolean {
    val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    val isTelevisionMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    val hasLeanback = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    val noTouchScreen = !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    return isTelevisionMode || (hasLeanback && noTouchScreen)
}

/**
 * 计算 TV 等效 960dp 画布所需目标 DPI：
 * 根治部分国产 240dpi 1080p 电视整套 UI 与 Compose Dialog/Popup 缩水 25% 的问题。
 */
public fun computeTvNormalizedDensityDpi(
    currentDensityDpi: Int,
    widthPx: Int,
): Int {
    if (widthPx <= 0 || currentDensityDpi <= 0) return currentDensityDpi
    val targetDpi = (widthPx * 160f / TV_CANONICAL_WIDTH_DP).roundToInt()
    return maxOf(currentDensityDpi, targetDpi)
}

/**
 * 在 Activity.attachBaseContext 阶段对 Android TV 应用 960dp 等效 DPI 归一化，
 * 让根视图与全部 Compose 子窗口（Dialog / AlertDialog / ModalBottomSheet / DropdownMenu）
 * 原生一致运行在 320dpi（1080p）或等效比例下。
 */
public fun Context.wrapTvNormalizedDensityContext(): Context {
    if (!runCatching { isTvDevice() }.getOrDefault(false)) return this
    val dm = resources.displayMetrics
    val currentConfig = resources.configuration
    val currentDpi = currentConfig.densityDpi.takeIf { it > 0 } ?: dm.densityDpi
    val targetDpi = computeTvNormalizedDensityDpi(currentDpi, dm.widthPixels)
    if (targetDpi <= currentDpi) return this
    val scale = currentDpi.toFloat() / targetDpi.toFloat()
    val overrideConfig = Configuration(currentConfig).apply {
        densityDpi = targetDpi
        if (screenWidthDp != Configuration.SCREEN_WIDTH_DP_UNDEFINED) {
            screenWidthDp = (screenWidthDp * scale).roundToInt().coerceAtLeast(1)
        }
        if (screenHeightDp != Configuration.SCREEN_HEIGHT_DP_UNDEFINED) {
            screenHeightDp = (screenHeightDp * scale).roundToInt().coerceAtLeast(1)
        }
        if (smallestScreenWidthDp != Configuration.SMALLEST_SCREEN_WIDTH_DP_UNDEFINED) {
            smallestScreenWidthDp = (smallestScreenWidthDp * scale).roundToInt().coerceAtLeast(1)
        }
    }
    return createConfigurationContext(overrideConfig)
}

@Composable
public fun rememberIsTvDevice(): Boolean {
    val context = LocalContext.current
    return remember(context) { context.isTvDevice() }
}
