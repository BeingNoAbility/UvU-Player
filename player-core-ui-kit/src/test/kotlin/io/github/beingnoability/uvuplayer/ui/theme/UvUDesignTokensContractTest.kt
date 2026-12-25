package io.github.beingnoability.uvuplayer.ui.theme

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.uvuplayer.platform.TV_CANONICAL_WIDTH_DP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UvUDesignTokensContractTest {

    @Test
    fun `all 12 UvUTvTypography styles enforce minimum 12_5sp fontSize and positive leading`() {
        val tvStyles = listOf(
            "displaySmall" to UvUTvTypography.displaySmall,
            "headlineMedium" to UvUTvTypography.headlineMedium,
            "headlineSmall" to UvUTvTypography.headlineSmall,
            "titleLarge" to UvUTvTypography.titleLarge,
            "titleMedium" to UvUTvTypography.titleMedium,
            "titleSmall" to UvUTvTypography.titleSmall,
            "bodyLarge" to UvUTvTypography.bodyLarge,
            "bodyMedium" to UvUTvTypography.bodyMedium,
            "bodySmall" to UvUTvTypography.bodySmall,
            "labelLarge" to UvUTvTypography.labelLarge,
            "labelMedium" to UvUTvTypography.labelMedium,
            "labelSmall" to UvUTvTypography.labelSmall,
        )
        assertEquals(12, tvStyles.size)

        tvStyles.forEach { (name, style) ->
            assertTrue(
                style.fontSize >= 12.5.sp,
                "UvUTvTypography.$name fontSize=${style.fontSize} must be >= 12.5.sp",
            )
            assertTrue(
                style.lineHeight > style.fontSize,
                "UvUTvTypography.$name lineHeight=${style.lineHeight} must be > fontSize=${style.fontSize}",
            )
        }
    }

    @Test
    fun `TvSpacing enforces 5 percent overscan safe area and monotonic spacing scale`() {
        assertEquals(48.dp, TvSpacing.tvOverscanHorizontal)
        assertEquals(27.dp, TvSpacing.tvOverscanVertical)

        val expectedHorizontalDp = TV_CANONICAL_WIDTH_DP * 0.05f
        val expectedVerticalDp = (TV_CANONICAL_WIDTH_DP * 9f / 16f) * 0.05f
        assertEquals(expectedHorizontalDp, TvSpacing.tvOverscanHorizontal.value, 1e-4f)
        assertEquals(expectedVerticalDp, TvSpacing.tvOverscanVertical.value, 1e-4f)

        assertTrue(TvSpacing.xs < TvSpacing.sm)
        assertTrue(TvSpacing.sm < TvSpacing.md)
        assertTrue(TvSpacing.md < TvSpacing.lg)
        assertTrue(TvSpacing.lg < TvSpacing.xl)
    }

    @Test
    fun `all UvUMotion animation durations stay within restrained 100 to 250 ms range`() {
        val durations = listOf(
            "PHONE_NAV_ENTER_MS" to UvUMotion.PHONE_NAV_ENTER_MS,
            "PHONE_NAV_EXIT_MS" to UvUMotion.PHONE_NAV_EXIT_MS,
            "TV_NAV_ENTER_MS" to UvUMotion.TV_NAV_ENTER_MS,
            "TV_NAV_EXIT_MS" to UvUMotion.TV_NAV_EXIT_MS,
            "EXPAND_MS" to UvUMotion.EXPAND_MS,
            "COLLAPSE_MS" to UvUMotion.COLLAPSE_MS,
            "CHEVRON_ROTATE_MS" to UvUMotion.CHEVRON_ROTATE_MS,
            "HUD_ENTER_MS" to UvUMotion.HUD_ENTER_MS,
            "HUD_EXIT_MS" to UvUMotion.HUD_EXIT_MS,
            "DRAWER_ENTER_MS" to UvUMotion.DRAWER_ENTER_MS,
            "DRAWER_EXIT_MS" to UvUMotion.DRAWER_EXIT_MS,
            "TV_PANE_FADE_MS" to UvUMotion.TV_PANE_FADE_MS,
        )
        assertEquals(12, durations.size)

        durations.forEach { (name, durationMs) ->
            assertTrue(
                durationMs in 100..250,
                "UvUMotion.$name=${durationMs}ms must be within 100..250 ms",
            )
        }
        assertTrue(UvUMotion.TV_NAV_ENTER_MS <= UvUMotion.PHONE_NAV_ENTER_MS)
        assertTrue(UvUMotion.TV_NAV_EXIT_MS <= UvUMotion.PHONE_NAV_EXIT_MS)
    }
}
