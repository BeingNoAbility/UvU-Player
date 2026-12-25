package io.github.beingnoability.uvuplayer.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UvUThemeContrastTest {

    private companion object {
        const val AA_NORMAL_TEXT_MIN_RATIO: Double = 4.5
        const val AA_NON_TEXT_MIN_RATIO: Double = 3.0
        const val DIMMED_TEXT_ALPHA: Float = 0.72f
    }

    private data class Rgba(val r: Double, val g: Double, val b: Double, val a: Double)

    private fun Color.toRgba(): Rgba = Rgba(
        r = red.toDouble(),
        g = green.toDouble(),
        b = blue.toDouble(),
        a = alpha.toDouble(),
    )

    private fun linearizeSrgbChannel(channel: Double): Double {
        val c = channel.coerceIn(0.0, 1.0)
        return if (c <= 0.04045) {
            c / 12.92
        } else {
            ((c + 0.055) / 1.055).pow(2.4)
        }
    }

    private fun relativeLuminance(color: Rgba): Double {
        val r = linearizeSrgbChannel(color.r)
        val g = linearizeSrgbChannel(color.g)
        val b = linearizeSrgbChannel(color.b)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun compositeSourceOver(foreground: Rgba, background: Rgba): Rgba {
        val fgAlpha = foreground.a.coerceIn(0.0, 1.0)
        val bgAlpha = background.a.coerceIn(0.0, 1.0)
        val outAlpha = fgAlpha + bgAlpha * (1.0 - fgAlpha)
        if (outAlpha <= 0.0) return Rgba(0.0, 0.0, 0.0, 0.0)
        val r = (foreground.r * fgAlpha + background.r * bgAlpha * (1.0 - fgAlpha)) / outAlpha
        val g = (foreground.g * fgAlpha + background.g * bgAlpha * (1.0 - fgAlpha)) / outAlpha
        val b = (foreground.b * fgAlpha + background.b * bgAlpha * (1.0 - fgAlpha)) / outAlpha
        return Rgba(
            r = r.coerceIn(0.0, 1.0),
            g = g.coerceIn(0.0, 1.0),
            b = b.coerceIn(0.0, 1.0),
            a = outAlpha.coerceIn(0.0, 1.0),
        )
    }

    private fun contrastRatio(foreground: Rgba, background: Rgba): Double {
        val effectiveFg = if (foreground.a < 1.0) {
            compositeSourceOver(foreground, background)
        } else {
            foreground
        }
        val l1 = relativeLuminance(effectiveFg)
        val l2 = relativeLuminance(background)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrastAtLeast(
        pairName: String,
        foreground: Rgba,
        background: Rgba,
        minRatio: Double,
    ) {
        val ratio = contrastRatio(foreground, background)
        assertTrue(
            ratio >= minRatio,
            "Expected $pairName contrast >= $minRatio:1, actual=${"%.2f".format(ratio)}:1",
        )
    }

    private fun assertContrastAtLeast(
        pairName: String,
        foreground: Color,
        background: Color,
        minRatio: Double,
    ) {
        assertContrastAtLeast(pairName, foreground.toRgba(), background.toRgba(), minRatio)
    }

    private fun assertSchemeTextPairsMeetAa(schemeName: String, scheme: ColorScheme) {
        val pairs = listOf(
            "$schemeName onPrimary/primary" to (scheme.onPrimary to scheme.primary),
            "$schemeName primary/surface" to (scheme.primary to scheme.surface),
            "$schemeName primary/background" to (scheme.primary to scheme.background),
            "$schemeName primary/surfaceContainerHighest" to (scheme.primary to scheme.surfaceContainerHighest),
            "$schemeName onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "$schemeName onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
            "$schemeName secondary/surface" to (scheme.secondary to scheme.surface),
            "$schemeName secondary/background" to (scheme.secondary to scheme.background),
            "$schemeName secondary/surfaceContainerHighest" to (scheme.secondary to scheme.surfaceContainerHighest),
            "$schemeName onSecondaryContainer/secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "$schemeName onBackground/background" to (scheme.onBackground to scheme.background),
            "$schemeName onSurface/surface" to (scheme.onSurface to scheme.surface),
            "$schemeName onSurface/surfaceVariant" to (scheme.onSurface to scheme.surfaceVariant),
            "$schemeName onSurface/surfaceContainerLowest" to (scheme.onSurface to scheme.surfaceContainerLowest),
            "$schemeName onSurface/surfaceContainerLow" to (scheme.onSurface to scheme.surfaceContainerLow),
            "$schemeName onSurface/surfaceContainer" to (scheme.onSurface to scheme.surfaceContainer),
            "$schemeName onSurface/surfaceContainerHigh" to (scheme.onSurface to scheme.surfaceContainerHigh),
            "$schemeName onSurface/surfaceContainerHighest" to (scheme.onSurface to scheme.surfaceContainerHighest),
            "$schemeName onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
            "$schemeName onSurfaceVariant/surfaceVariant" to (scheme.onSurfaceVariant to scheme.surfaceVariant),
            "$schemeName onSurfaceVariant/surfaceContainerHighest" to (scheme.onSurfaceVariant to scheme.surfaceContainerHighest),
        )
        pairs.forEach { (name, colors) ->
            assertContrastAtLeast(name, colors.first, colors.second, AA_NORMAL_TEXT_MIN_RATIO)
        }
    }

    @Test
    fun `wcag luminance and porter-duff compositing math satisfy canonical boundaries`() {
        assertEquals(0.0, relativeLuminance(Color.Black.toRgba()), 1e-9)
        assertEquals(1.0, relativeLuminance(Color.White.toRgba()), 1e-9)
        assertEquals(21.0, contrastRatio(Color.White.toRgba(), Color.Black.toRgba()), 1e-6)
        assertEquals(1.0, contrastRatio(Color(0xFF336699).toRgba(), Color(0xFF336699).toRgba()), 1e-6)

        val halfWhiteOnBlack = compositeSourceOver(Rgba(1.0, 1.0, 1.0, 0.5), Color.Black.toRgba())
        assertEquals(0.5, halfWhiteOnBlack.r, 1e-9)
        assertEquals(0.5, halfWhiteOnBlack.g, 1e-9)
        assertEquals(0.5, halfWhiteOnBlack.b, 1e-9)
        assertEquals(1.0, halfWhiteOnBlack.a, 1e-9)
    }

    @Test
    fun `dark color scheme semantic text pairs meet WCAG AA 4_5 contrast`() {
        assertSchemeTextPairsMeetAa("Dark", UvUDarkColorScheme)
    }

    @Test
    fun `light color scheme semantic text pairs meet WCAG AA 4_5 contrast`() {
        assertSchemeTextPairsMeetAa("Light", UvULightColorScheme)
    }

    @Test
    fun `outline tokens meet WCAG 1_4_11 non-text 3_0 contrast on surface and highest container`() {
        assertContrastAtLeast(
            "Dark outline/surface",
            UvUDarkColorScheme.outline,
            UvUDarkColorScheme.surface,
            AA_NON_TEXT_MIN_RATIO,
        )
        assertContrastAtLeast(
            "Dark outline/surfaceContainerHighest",
            UvUDarkColorScheme.outline,
            UvUDarkColorScheme.surfaceContainerHighest,
            AA_NON_TEXT_MIN_RATIO,
        )
        assertContrastAtLeast(
            "Light outline/surface",
            UvULightColorScheme.outline,
            UvULightColorScheme.surface,
            AA_NON_TEXT_MIN_RATIO,
        )
        assertContrastAtLeast(
            "Light outline/surfaceContainerHighest",
            UvULightColorScheme.outline,
            UvULightColorScheme.surfaceContainerHighest,
            AA_NON_TEXT_MIN_RATIO,
        )
    }

    @Test
    fun `dimmed 0_72 alpha onSurface text over surfaceContainerHighest meets WCAG AA 4_5 in dark and light`() {
        val darkDimmed = UvUDarkColorScheme.onSurface.copy(alpha = DIMMED_TEXT_ALPHA)
        assertContrastAtLeast(
            "Dark dimmed onSurface/surfaceContainerHighest",
            darkDimmed,
            UvUDarkColorScheme.surfaceContainerHighest,
            AA_NORMAL_TEXT_MIN_RATIO,
        )

        val lightDimmed = UvULightColorScheme.onSurface.copy(alpha = DIMMED_TEXT_ALPHA)
        assertContrastAtLeast(
            "Light dimmed onSurface/surfaceContainerHighest",
            lightDimmed,
            UvULightColorScheme.surfaceContainerHighest,
            AA_NORMAL_TEXT_MIN_RATIO,
        )
    }

    @Test
    fun `overlay tokens over worst-case black and white video backgrounds meet WCAG AA 4_5`() {
        val overlay = UvUOverlayTokens()
        val videoBackgrounds = listOf(
            "black video #000000" to Color(0xFF000000),
            "white video #FFFFFF" to Color(0xFFFFFFFF),
        )
        val focusRing = UvUDarkColorScheme.primary

        videoBackgrounds.forEach { (videoName, videoBg) ->
            val effectivePanel = compositeSourceOver(overlay.panelSurface.toRgba(), videoBg.toRgba())
            val effectiveChip = compositeSourceOver(overlay.chipSurface.toRgba(), videoBg.toRgba())

            assertContrastAtLeast(
                "overlay primaryContent/panelSurface over $videoName",
                overlay.primaryContent.toRgba(),
                effectivePanel,
                AA_NORMAL_TEXT_MIN_RATIO,
            )
            assertContrastAtLeast(
                "overlay secondaryContent/panelSurface over $videoName",
                overlay.secondaryContent.toRgba(),
                effectivePanel,
                AA_NORMAL_TEXT_MIN_RATIO,
            )
            assertContrastAtLeast(
                "overlay primaryContent/chipSurface over $videoName",
                overlay.primaryContent.toRgba(),
                effectiveChip,
                AA_NORMAL_TEXT_MIN_RATIO,
            )
            assertContrastAtLeast(
                "overlay secondaryContent/chipSurface over $videoName",
                overlay.secondaryContent.toRgba(),
                effectiveChip,
                AA_NORMAL_TEXT_MIN_RATIO,
            )
            assertContrastAtLeast(
                "overlay focusRing/panelSurface over $videoName",
                focusRing.toRgba(),
                effectivePanel,
                AA_NORMAL_TEXT_MIN_RATIO,
            )
        }
    }
}
