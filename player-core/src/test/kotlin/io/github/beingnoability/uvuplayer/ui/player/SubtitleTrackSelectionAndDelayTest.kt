package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.media.MAX_BITMAP_SUBTITLE_BYTES
import io.github.beingnoability.uvuplayer.core.media.MAX_EXTERNAL_SUBTITLE_BYTES
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.SubtitlePrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleTrackSelectionAndDelayTest {

    @Test
    fun `12轨内封PGS两级匹配跳过Forced与繁体精准选中简体中文`() {
        val tracks = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "English", lang = "eng", selected = true),
            TrackInfo(id = 2, type = TrackType.SUBTITLE, title = "French", lang = "fre"),
            TrackInfo(id = 3, type = TrackType.SUBTITLE, title = "Chinese Forced", lang = "chi"),
            TrackInfo(id = 4, type = TrackType.SUBTITLE, title = "Traditional Chinese", lang = "chi"),
            TrackInfo(id = 5, type = TrackType.SUBTITLE, title = "Simplified Chinese", lang = "chi"),
        )
        val picked = pickPreferredSubtitleTrack(
            subtitles = tracks,
            pattern = DEFAULT_SUBTITLE_TRACK_PATTERN,
            preferSimplifiedChinese = true,
        )
        assertEquals(5, picked?.id)
    }

    @Test
    fun `无显式简体时跳过繁体选中通用中文且忽略Forced`() {
        val tracks = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "English", lang = "eng", selected = true),
            TrackInfo(id = 2, type = TrackType.SUBTITLE, title = "强制字幕", lang = "zho"),
            TrackInfo(id = 3, type = TrackType.SUBTITLE, title = "繁體中文", lang = "zho"),
            TrackInfo(id = 4, type = TrackType.SUBTITLE, title = "Chinese", lang = "zho"),
        )
        val picked = pickPreferredSubtitleTrack(
            subtitles = tracks,
            pattern = DEFAULT_SUBTITLE_TRACK_PATTERN,
            preferSimplifiedChinese = true,
        )
        assertEquals(4, picked?.id)
    }

    @Test
    fun `统一4级字幕优先级：文本外挂高于内封文本、内封文本高于图形外挂、图形外挂高于内封PGS`() {
        val settings = PlayerSessionSettings(subtitle = SubtitlePrefs(autoLoadSiblingSubtitle = true))
        val textCand = io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate(
            displayName = "movie.chs.ass",
            fetch = { false },
        )
        val graphicsCand = io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate(
            displayName = "movie.chs.sup",
            fetch = { false },
        )
        val englishOnly = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "English", lang = "eng", codec = "subrip", selected = true),
        )
        assertTrue(shouldAutoLoadSiblingSubtitle(englishOnly, settings))
        assertEquals(textCand, selectAutoLoadSiblingCandidate(listOf(textCand, graphicsCand), englishOnly, settings))
        assertEquals(graphicsCand, selectAutoLoadSiblingCandidate(listOf(graphicsCand), englishOnly, settings))

        val forcedChineseOnly = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "Chinese Forced", lang = "chi", codec = "subrip", selected = true),
        )
        assertEquals(graphicsCand, selectAutoLoadSiblingCandidate(listOf(graphicsCand), forcedChineseOnly, settings))

        // 内封首选中文文本轨存在时：允许同目录文本外挂覆盖，但禁止同目录图形外挂降级覆盖
        val hasSimplifiedChineseText = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "ass", selected = true),
        )
        assertEquals(textCand, selectAutoLoadSiblingCandidate(listOf(textCand, graphicsCand), hasSimplifiedChineseText, settings))
        assertEquals(null, selectAutoLoadSiblingCandidate(listOf(graphicsCand), hasSimplifiedChineseText, settings))

        // 内封仅有蓝光 PGS / DVB 位图中文轨时：同目录文本外挂与同目录图形外挂均可自动挂载（文本优先）
        val hasSimplifiedChinesePgs = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "hdmv_pgs_subtitle", selected = true),
        )
        assertEquals(textCand, selectAutoLoadSiblingCandidate(listOf(textCand, graphicsCand), hasSimplifiedChinesePgs, settings))
        assertEquals(graphicsCand, selectAutoLoadSiblingCandidate(listOf(graphicsCand), hasSimplifiedChinesePgs, settings))

        val hasDvbSubsOnly = listOf(
            TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "dvbsubs", selected = true),
        )
        assertEquals(graphicsCand, selectAutoLoadSiblingCandidate(listOf(graphicsCand), hasDvbSubsOnly, settings))

        // 同级语言内封同时存在图形 PGS 与文本 ASS 时，pickPreferredSubtitleTrack 优先选中文本轨
        val mixedChineseEmbedded = listOf(
            TrackInfo(id = 10, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "hdmv_pgs_subtitle"),
            TrackInfo(id = 11, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "ass"),
        )
        assertEquals(11, pickPreferredSubtitleTrack(mixedChineseEmbedded, DEFAULT_SUBTITLE_TRACK_PATTERN, true)?.id)

        val disabled = PlayerSessionSettings(subtitle = SubtitlePrefs(autoLoadSiblingSubtitle = false))
        assertFalse(shouldAutoLoadSiblingSubtitle(englishOnly, disabled))
        assertEquals(null, selectAutoLoadSiblingCandidate(listOf(textCand), englishOnly, disabled))
    }

    @Test
    fun `SiblingSubtitleMatcher 支持 sup 文本优先于 sup 并扩充中文命名及 200MiB 上限`() {
        val entries = listOf(
            MediaEntry("Venom.mkv", "/Venom.mkv", isDirectory = false),
            MediaEntry("Venom.chs.sup", "/Venom.chs.sup", isDirectory = false),
            MediaEntry("Venom.简体.ass", "/Venom.简体.ass", isDirectory = false),
            MediaEntry("Venom.繁日.srt", "/Venom.繁日.srt", isDirectory = false),
        )
        val ranked = SiblingSubtitleMatcher.automaticCandidates(entries, "Venom.mkv", "sc")
        assertEquals(listOf("Venom.简体.ass", "Venom.chs.sup", "Venom.繁日.srt"), ranked.map { it.name })
        assertEquals(3, SiblingSubtitleMatcher.allSubtitles(entries).size)

        assertEquals(MAX_BITMAP_SUBTITLE_BYTES, maxExternalSubtitleBytesFor("Venom.chs.sup"))
        assertEquals(MAX_BITMAP_SUBTITLE_BYTES, maxExternalSubtitleBytesFor("MOVIE.SUP"))
        assertEquals(MAX_EXTERNAL_SUBTITLE_BYTES, maxExternalSubtitleBytesFor("Venom.简体.ass"))
    }

    @Test
    fun `stepSubDelaySec 0_1s 步进精确舍入绝不卡死在 0_7s 或从 0_3s 跳档`() {
        var cur = 0.0
        for (i in 1..15) {
            cur = stepSubDelaySec(cur, 0.1)
            assertEquals(i / 10.0, cur, "step +0.1 #$i")
        }
        for (i in 14 downTo -15) {
            cur = stepSubDelaySec(cur, -0.1)
            assertEquals(i / 10.0, cur, "step -0.1 -> $i/10")
        }
        assertEquals(30.0, stepSubDelaySec(29.8, 0.5))
        assertEquals(-30.0, stepSubDelaySec(-29.8, -0.5))
        assertEquals(0.0, stepSubDelaySec(-0.1, 0.1))
    }
}
