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
            assertEquals(ThemeMode.SYSTEM, phoneRepo.state.value.appearance.themeMode)

            phoneRepo.update { it.copy(appearance = it.appearance.copy(themeMode = ThemeMode.LIGHT)) }
            assertEquals(ThemeMode.LIGHT, phoneRepo.state.value.appearance.themeMode)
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
            assertEquals(ThemeMode.DARK, tvRepo.state.value.appearance.themeMode)

            tvRepo.useDefaultsAfterLoadFailure()
            assertEquals(SettingsLoadState.Loaded, tvRepo.loadState.value)
            assertEquals(ThemeMode.DARK, tvRepo.state.value.appearance.themeMode)
        } finally {
            tvScope.cancel()
        }
    }

    @Test
    fun `SettingsRepositoryImpl sanitizes removed hwdec auto-copy, clamps cacheSize, and normalizes shared extension proxy`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val storage = FakeStorage()
        storage.putString("hwdec", "auto-copy")
        storage.putInt("cacheSize", 999)
        storage.putInt("doubleTapSeekSeconds", 7)
        storage.putString("playbackEndBehavior", "LOOP_LIST")
        storage.putString("pluginNetworkProxyUrl", "http://127.0.0.1:7890/")
        try {
            val repo = SettingsRepositoryImpl(storage, scope)
            repo.awaitLoaded()
            assertEquals("mediacodec", repo.state.value.playback.hwdec)
            assertEquals(SettingBounds.CACHE_SIZE_MAX_MIB, repo.state.value.playback.cacheSize)
            assertEquals(SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS, repo.state.value.playback.doubleTapSeekSeconds)
            assertEquals(PlaybackEndBehavior.LOOP_LIST, repo.state.value.playback.playbackEndBehavior)
            assertEquals("http://127.0.0.1:7890", repo.state.value.appearance.pluginNetworkProxyUrl)

            repo.update {
                it.copy(
                    playback = it.playback.copy(
                        cacheSize = 4,
                        audioVolumeBoostPercent = 999,
                        doubleTapSeekSeconds = 15,
                        playbackEndBehavior = PlaybackEndBehavior.SHUFFLE,
                    ),
                    appearance = it.appearance.copy(pluginNetworkProxyUrl = "not-a-valid-proxy"),
                )
            }
            assertEquals(SettingBounds.CACHE_SIZE_MIN_MIB, repo.state.value.playback.cacheSize)
            assertEquals(SettingBounds.VOLUME_BOOST_MAX_PERCENT, repo.state.value.playback.audioVolumeBoostPercent)
            assertEquals(15, repo.state.value.playback.doubleTapSeekSeconds)
            assertEquals(15, storage.getInt("doubleTapSeekSeconds", -1))
            assertEquals(PlaybackEndBehavior.SHUFFLE, repo.state.value.playback.playbackEndBehavior)
            assertEquals("SHUFFLE", storage.getString("playbackEndBehavior"))
            assertEquals("", repo.state.value.appearance.pluginNetworkProxyUrl)

            // Invalid doubleTapSeekSeconds sanitizes back to 10
            repo.update { it.copy(playback = it.playback.copy(doubleTapSeekSeconds = 999)) }
            assertEquals(SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS, repo.state.value.playback.doubleTapSeekSeconds)
            assertEquals(SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS, storage.getInt("doubleTapSeekSeconds", -1))
        } finally {
            scope.cancel()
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
