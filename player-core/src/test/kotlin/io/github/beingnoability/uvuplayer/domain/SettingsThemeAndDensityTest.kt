package io.github.beingnoability.uvuplayer.domain

import androidx.compose.ui.unit.sp
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.platform.computeTvNormalizedDensityDpi
import io.github.beingnoability.uvuplayer.ui.theme.TvSpacing
import io.github.beingnoability.uvuplayer.ui.theme.UvUTvTypography
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettingsThemeAndDensityTest {

    private class FakeStorage(
        private val failReads: Boolean = false,
    ) : Storage {
        private val map = LinkedHashMap<String, Any>()
        override suspend fun getString(key: String, default: String?): String? {
            if (failReads) error("disk error")
            return map[key] as? String ?: default
        }
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean {
            if (failReads) error("disk error")
            return map[key] as? Boolean ?: default
        }
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int {
            if (failReads) error("disk error")
            return map[key] as? Int ?: default
        }
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun `ThemeMode persists and honors injected TV DARK vs Phone SYSTEM defaults`() = runBlocking {
        val phoneScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val phoneStorage = FakeStorage()
        try {
            val phoneRepo = SettingsRepositoryImpl(phoneStorage, phoneScope, defaultThemeMode = ThemeMode.SYSTEM)
            phoneRepo.awaitLoaded()
            assertEquals(ThemeMode.SYSTEM, phoneRepo.state.value.themeMode)

            phoneRepo.update { it.copy(themeMode = ThemeMode.LIGHT) }
            assertEquals(ThemeMode.LIGHT, phoneRepo.state.value.themeMode)
            assertEquals("LIGHT", phoneStorage.getString("themeMode"))
        } finally {
            phoneScope.cancel()
        }

        val tvScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val failingStorage = FakeStorage(failReads = true)
        try {
            val tvRepo = SettingsRepositoryImpl(failingStorage, tvScope, defaultThemeMode = ThemeMode.DARK)
            tvRepo.awaitLoaded()
            assertTrue(tvRepo.loadState.value is SettingsLoadState.Failed)
            assertEquals(ThemeMode.DARK, tvRepo.state.value.themeMode)

            tvRepo.useDefaultsAfterLoadFailure()
            assertEquals(SettingsLoadState.Loaded, tvRepo.loadState.value)
            assertEquals(ThemeMode.DARK, tvRepo.state.value.themeMode)
        } finally {
            tvScope.cancel()
        }
    }

    @Test
    fun `computeTvNormalizedDensityDpi normalizes 240dpi 1080p TV to 320dpi and preserves higher DPI`() {
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 1920))
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 1920))
        assertEquals(213, computeTvNormalizedDensityDpi(currentDensityDpi = 160, widthPx = 1280))
        assertEquals(640, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 3840))
        assertEquals(240, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 0))
    }

    @Test
    fun `UvUTvTypography enforces 12_5sp minimum floor and TvSpacing uses 5 percent overscan`() {
        val styles = listOf(
            UvUTvTypography.displaySmall,
            UvUTvTypography.headlineMedium,
            UvUTvTypography.headlineSmall,
            UvUTvTypography.titleLarge,
            UvUTvTypography.titleMedium,
            UvUTvTypography.titleSmall,
            UvUTvTypography.bodyLarge,
            UvUTvTypography.bodyMedium,
            UvUTvTypography.bodySmall,
            UvUTvTypography.labelLarge,
            UvUTvTypography.labelMedium,
            UvUTvTypography.labelSmall,
        )
        styles.forEach { style ->
            assertTrue(
                style.fontSize >= 12.5.sp,
                "Expected TV fontSize >= 12.5sp (25px @1080p) but got ${style.fontSize}",
            )
        }
        assertEquals(48f, TvSpacing.tvOverscanHorizontal.value)
        assertEquals(27f, TvSpacing.tvOverscanVertical.value)
    }
}
