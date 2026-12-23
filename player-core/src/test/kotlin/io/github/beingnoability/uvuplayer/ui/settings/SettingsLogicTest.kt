package io.github.beingnoability.uvuplayer.ui.settings

import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.ui.HomeTab
import io.github.beingnoability.uvuplayer.ui.resolveStartupHomeTab
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsLogicTest {

    @Test
    fun `filterUsableSubtitleFonts removes clock emoji and symbol fonts while preserving current selection and fallback`() {
        val raw = listOf(
            "AndroidClock",
            "NotoColorEmoji",
            "NotoSansCJK-Regular",
            "NotoSansSymbols-Regular",
            "Roboto-Regular",
        )
        assertEquals(
            listOf("NotoSansCJK-Regular", "Roboto-Regular"),
            filterUsableSubtitleFonts(raw, currentSelectedFont = ""),
        )

        // Keeps currently selected font even if it matches an excluded prefix
        assertEquals(
            listOf("NotoSansCJK-Regular", "NotoSansSymbols-Regular", "Roboto-Regular"),
            filterUsableSubtitleFonts(raw, currentSelectedFont = "NotoSansSymbols-Regular"),
        )

        // Falls back to original list if all entries would be filtered out
        val onlyExcluded = listOf("AndroidClock", "NotoColorEmoji")
        assertEquals(onlyExcluded, filterUsableSubtitleFonts(onlyExcluded, currentSelectedFont = ""))
        assertEquals(emptyList(), filterUsableSubtitleFonts(emptyList(), currentSelectedFont = ""))
    }

    @Test
    fun `resolveAudioTrackPresetLabelRes identifies presets and custom regex`() {
        assertEquals(R.string.ui_settings_audio_preset_ja, resolveAudioTrackPresetLabelRes(DEFAULT_AUDIO_TRACK_PATTERN))
        assertEquals(R.string.ui_settings_audio_preset_default, resolveAudioTrackPresetLabelRes(""))
        assertEquals(R.string.ui_settings_audio_preset_custom, resolveAudioTrackPresetLabelRes("custom-track-regex"))
    }

    @Test
    fun `resolveStartupHomeTab falls back to MEDIA_SOURCE whenever recordPlaybackHistory is disabled`() {
        assertEquals(HomeTab.RECENT, resolveStartupHomeTab(StartupHome.RECENT, recordPlaybackHistory = true))
        assertEquals(HomeTab.MEDIA_SOURCE, resolveStartupHomeTab(StartupHome.MEDIA_SOURCE, recordPlaybackHistory = true))
        assertEquals(HomeTab.MEDIA_SOURCE, resolveStartupHomeTab(StartupHome.RECENT, recordPlaybackHistory = false))
        assertEquals(HomeTab.MEDIA_SOURCE, resolveStartupHomeTab(StartupHome.MEDIA_SOURCE, recordPlaybackHistory = false))
    }
}
