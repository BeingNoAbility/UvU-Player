package io.github.beingnoability.uvuplayer.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class TvDensityNormalizationTest {
    @Test
    fun `1080p 240dpi TV normalizes up to 320dpi while 320dpi and 4K stay unchanged or scale accurately`() {
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 1920))
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 1920))
        assertEquals(640, computeTvNormalizedDensityDpi(currentDensityDpi = 480, widthPx = 3840))
        assertEquals(240, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 0))
    }
}
