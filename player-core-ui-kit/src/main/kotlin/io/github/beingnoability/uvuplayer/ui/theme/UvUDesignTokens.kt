package io.github.beingnoability.uvuplayer.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 统一 Material3 字体阶梯（手机端基线）。 */
public val UvUTypography: Typography = Typography(
    displaySmall = TextStyle(
        fontSize = 32.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    headlineSmall = TextStyle(
        fontSize = 24.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.15.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.25.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.3.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
    ),
)

/**
 * Android TV 10-Foot 字体阶梯（基于 960x540dp 等效画布，1080p 下 1dp = 2px）：
 * 全部正文与标签字号 >= 12.5sp（>= 25px @ 1080p），确保 3 米客厅观距清晰可读。
 */
public val UvUTvTypography: Typography = Typography(
    displaySmall = TextStyle(
        fontSize = 32.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleLarge = TextStyle(
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.2.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp,
    ),
)

/** 统一克制动效时长令牌（ms），根除 NavHost 默认 700ms 滞重感与慢速跨淡。 */
public object UvUMotion {
    public const val PHONE_NAV_ENTER_MS: Int = 200
    public const val PHONE_NAV_EXIT_MS: Int = 170
    public const val TV_NAV_ENTER_MS: Int = 150
    public const val TV_NAV_EXIT_MS: Int = 120
    public const val EXPAND_MS: Int = 200
    public const val COLLAPSE_MS: Int = 160
    public const val CHEVRON_ROTATE_MS: Int = 180
    public const val HUD_ENTER_MS: Int = 140
    public const val HUD_EXIT_MS: Int = 180
    public const val DRAWER_ENTER_MS: Int = 200
    public const val DRAWER_EXIT_MS: Int = 160
    public const val TV_PANE_FADE_MS: Int = 100
}

/** 统一 Material3 圆角体系。 */
public val UvUShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

/** 统一间距与 TV 安全过扫描边距令牌。 */
@Immutable
public data class UvUSpacing(
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val lg: Dp = 16.dp,
    val xl: Dp = 24.dp,
    val tvOverscanHorizontal: Dp = 48.dp,
    val tvOverscanVertical: Dp = 27.dp,
)

/** TV 端 5% Overscan 安全边距令牌（960x540dp 画布下 48dp 水平 / 27dp 垂直）。 */
public val TvSpacing: UvUSpacing = UvUSpacing(
    tvOverscanHorizontal = 48.dp,
    tvOverscanVertical = 27.dp,
)

/** 播放器暗色叠加层语义令牌（控制栏、遮罩、面板、提示气泡）。 */
@Immutable
public data class UvUOverlayTokens(
    val scrim: Color = Color(0x99000000),
    val panelSurface: Color = Color(0xE014141A),
    val chipSurface: Color = Color(0xCC1E1E26),
    val primaryContent: Color = Color(0xFFF2F2F7),
    val secondaryContent: Color = Color(0xB8F2F2F7),
)

public val LocalUvUSpacing: ProvidableCompositionLocal<UvUSpacing> = staticCompositionLocalOf { UvUSpacing() }

public val LocalUvUOverlayTokens: ProvidableCompositionLocal<UvUOverlayTokens> = staticCompositionLocalOf { UvUOverlayTokens() }

/**
 * 供 `Modifier.Node`（如 [tvFocusHighlight]）直接读取的焦点环颜色令牌。
 * Material3 内部 `LocalColorScheme` 为 `internal` 不可跨模块在 `Modifier.Node` 读取，
 * 因此由 [UvUTheme] 与 [UvUPlayerOverlayTheme] 显式同步提供。
 */
public val LocalUvUFocusRingColor: ProvidableCompositionLocal<Color> = compositionLocalOf { Color(0xFF8AB4F8) }

public object UvUDesignTokens {
    public val spacing: UvUSpacing
        @Composable get() = LocalUvUSpacing.current

    public val overlay: UvUOverlayTokens
        @Composable get() = LocalUvUOverlayTokens.current

    public val focusRingColor: Color
        @Composable get() = LocalUvUFocusRingColor.current
}
