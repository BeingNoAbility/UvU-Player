package io.github.beingnoability.uvuplayer.ui.settings

import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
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
    fun `resolveAudioTrackPresetLabel identifies presets and custom regex`() {
        assertEquals("日语优先", resolveAudioTrackPresetLabel(DEFAULT_AUDIO_TRACK_PATTERN))
        assertEquals("跟随文件默认", resolveAudioTrackPresetLabel(""))
        assertEquals("自定义规则", resolveAudioTrackPresetLabel("custom-track-regex"))
    }
}
