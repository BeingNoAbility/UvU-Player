package io.github.beingnoability.uvuplayer.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.platform.TV_CANONICAL_WIDTH_DP
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice

// 保留现有深/浅主色调基线，补齐完整 Material3 容器色阶与语义角色（已按 WCAG 2.1 数学验证 AA / 非文本对比度）
internal val UvUDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF0A244D),
    primaryContainer = Color(0xFF1E3A63),
    onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = Color(0xFFE2B5C4),
    onSecondary = Color(0xFF42212E),
    secondaryContainer = Color(0xFF5A3544),
    onSecondaryContainer = Color(0xFFFFD9E4),
    background = Color(0xFF101014),
    onBackground = Color(0xFFE6E6EC),
    surface = Color(0xFF1A1A20),
    onSurface = Color(0xFFE6E6EC),
    surfaceVariant = Color(0xFF282832),
    onSurfaceVariant = Color(0xFFB8B8C6),
    surfaceContainerLowest = Color(0xFF0C0C10),
    surfaceContainerLow = Color(0xFF15151B),
    surfaceContainer = Color(0xFF1D1D24),
    surfaceContainerHigh = Color(0xFF25252E),
    surfaceContainerHighest = Color(0xFF2F2F3A),
    outline = Color(0xFF7C7C8C),
    outlineVariant = Color(0xFF3A3A46),
)

internal val UvULightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF1A5CC8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD8E6FF),
    onPrimaryContainer = Color(0xFF0B2B66),
    secondary = Color(0xFFA33D5F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFD9E3),
    onSecondaryContainer = Color(0xFF461326),
    background = Color(0xFFF7F7FA),
    onBackground = Color(0xFF1A1B20),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1B20),
    surfaceVariant = Color(0xFFE8E9F0),
    onSurfaceVariant = Color(0xFF4E505D),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F5F9),
    surfaceContainer = Color(0xFFEEEFF5),
    surfaceContainerHigh = Color(0xFFE7E8F0),
    surfaceContainerHighest = Color(0xFFDFE1EB),
    outline = Color(0xFF757784),
    outlineVariant = Color(0xFFC8CAD6),
)

private val DefaultSpacing = UvUSpacing()
private val DefaultOverlayTokens = UvUOverlayTokens()

@Composable
private fun rememberEffectiveDensity(isTv: Boolean): Density {
    val current = LocalDensity.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width
    return remember(isTv, current, containerWidthPx) {
        if (isTv && containerWidthPx > 0) {
            val minDensity = containerWidthPx / TV_CANONICAL_WIDTH_DP
            if (current.density < minDensity - 0.01f) {
                Density(density = minDensity, fontScale = current.fontScale)
            } else {
                current
            }
        } else {
            current
        }
    }
}

@Composable
public fun UvUTheme(
    isTv: Boolean = rememberIsTvDevice(),
    dynamicColor: Boolean = true,
    themeMode: ThemeMode = if (isTv) ThemeMode.DARK else ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val dynamic: ColorScheme? = if (!isTv && dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else null
    val colorScheme = dynamic ?: if (darkTheme) UvUDarkColorScheme else UvULightColorScheme
    val effectiveDensity = rememberEffectiveDensity(isTv)
    SetupPlatformChrome(darkTheme)
    CompositionLocalProvider(
        LocalDensity provides effectiveDensity,
        LocalUvUSpacing provides if (isTv) TvSpacing else DefaultSpacing,
        LocalUvUOverlayTokens provides DefaultOverlayTokens,
        LocalUvUFocusRingColor provides colorScheme.primary,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = if (isTv) UvUTvTypography else UvUTypography,
            shapes = UvUShapes,
            content = content,
        )
    }
}

/**
 * 播放器覆盖层专用暗色隔离主题：
 * 即使宿主 App 处于浅色模式，播放器内的控制栏、右侧评论抽屉、弹窗、技术信息面板与错误恢复页
 * 也始终工作在暗色 Material3 语义色系下，并显式同步 [LocalUvUFocusRingColor] 与 TV 排版/间距。
 */
@Composable
public fun UvUPlayerOverlayTheme(
    isTv: Boolean = rememberIsTvDevice(),
    content: @Composable () -> Unit,
) {
    val effectiveDensity = rememberEffectiveDensity(isTv)
    CompositionLocalProvider(
        LocalDensity provides effectiveDensity,
        LocalUvUSpacing provides if (isTv) TvSpacing else DefaultSpacing,
        LocalUvUOverlayTokens provides DefaultOverlayTokens,
        LocalUvUFocusRingColor provides UvUDarkColorScheme.primary,
    ) {
        MaterialTheme(
            colorScheme = UvUDarkColorScheme,
            typography = if (isTv) UvUTvTypography else UvUTypography,
            shapes = UvUShapes,
            content = content,
        )
    }
}

/** 使用窗口容器实际高度计算弹窗/抽屉尺寸，替代已废弃的 LocalConfiguration.screenHeightDp。 */
@Composable
public fun rememberWindowContainerHeightDp(): Dp {
    val containerHeightPx = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    return with(density) { containerHeightPx.toDp() }
}

/** 使用窗口容器实际宽度计算弹窗/底栏高度约束。 */
@Composable
public fun rememberWindowContainerWidthDp(): Dp {
    val containerWidthPx = LocalWindowInfo.current.containerSize.width
    val density = LocalDensity.current
    return with(density) { containerWidthPx.toDp() }
}

@Composable
private fun SetupPlatformChrome(darkTheme: Boolean) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.Transparent.toArgb()
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }
}
