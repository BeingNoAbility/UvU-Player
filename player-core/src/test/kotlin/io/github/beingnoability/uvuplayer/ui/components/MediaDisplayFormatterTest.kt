package io.github.beingnoability.uvuplayer.ui.components

import io.github.beingnoability.uvuplayer.core.media.VIDEO_EXTENSIONS
import kotlin.test.Test
import kotlin.test.assertEquals

class MediaDisplayFormatterTest {

    @Test
    fun `cleanMediaDisplayTitle strips all 18 video extensions while preserving interior dots and non-video suffixes`() {
        assertEquals(18, VIDEO_EXTENSIONS.size)
        for (ext in VIDEO_EXTENSIONS) {
            assertEquals("Show.Name.S01E05", cleanMediaDisplayTitle("Show.Name.S01E05.$ext"))
            assertEquals("Show.Name.S01E05", cleanMediaDisplayTitle("Show.Name.S01E05.${ext.uppercase()}"))
        }
        assertEquals("Re.Zero.S02E01.1080p", cleanMediaDisplayTitle("Re.Zero.S02E01.1080p.mkv"))
        assertEquals("Frieren Ep 01+Special", cleanMediaDisplayTitle("Frieren%20Ep%2001+Special.mp4"))
        assertEquals("example.com", cleanMediaDisplayTitle("example.com"))
        assertEquals("readme.txt", cleanMediaDisplayTitle("readme.txt"))
        assertEquals(".mkv", cleanMediaDisplayTitle(".mkv"))
        assertEquals("", cleanMediaDisplayTitle("   "))
    }

    @Test
    fun `formatCleanSourceSubtitle cleans local paths SAF tree URIs WebDAV and SMB`() {
        assertEquals(
            "内部存储/Movies/Anime",
            formatCleanSourceSubtitle("LOCAL", "file:///storage/emulated/0/Movies/Anime"),
        )
        assertEquals(
            "内部存储/Movies/Anime",
            formatCleanSourceSubtitle("LOCAL", "File:///storage/emulated/0/Movies/Anime"),
        )
        assertEquals(
            "/storage/emulated/01/Videos",
            formatCleanSourceSubtitle("LOCAL", "/storage/emulated/01/Videos"),
        )
        assertEquals(
            "内部存储",
            formatCleanSourceSubtitle("LOCAL", "/storage/emulated/0"),
        )
        assertEquals(
            "内部存储/Movies/番剧",
            formatCleanSourceSubtitle(
                "LOCAL",
                "content://com.android.externalstorage.documents/tree/primary%3AMovies%2F%E7%95%AA%E5%89%A7",
            ),
        )
        assertEquals(
            "存储 (SD01)/Videos",
            formatCleanSourceSubtitle(
                "LOCAL",
                "content://com.android.externalstorage.documents/tree/SD01%3AVideos",
            ),
        )
        assertEquals(
            "nas.local:5244/dav",
            formatCleanSourceSubtitle("WEBDAV", "https://nas.local:5244/dav/"),
        )
        assertEquals(
            "192.168.1.20/share",
            formatCleanSourceSubtitle("SMB", "smb://192.168.1.20/share/"),
        )
    }

    @Test
    fun `formatRemainingTime and formatBrowserDirectorySummary handle boundaries`() {
        assertEquals("", formatRemainingTime(10_000L, 0L))
        assertEquals("已看完", formatRemainingTime(96_000L, 100_000L))
        assertEquals("已看完", formatRemainingTime(1_420_000L, 1_440_000L))
        assertEquals("剩余不足 1 分钟", formatRemainingTime(14_000L, 30_000L))
        assertEquals("剩余不足 1 分钟", formatRemainingTime(21_000L, 45_000L))
        assertEquals("剩余不足 1 分钟", formatRemainingTime(250_000L, 300_000L))
        assertEquals("剩余 12 分钟", formatRemainingTime(720_000L, 1_440_000L))
        assertEquals("剩余 1 小时 30 分钟", formatRemainingTime(0L, 5_400_000L))
        assertEquals("剩余 2 小时", formatRemainingTime(0L, 7_200_000L))

        assertEquals("12 个视频 · 2 个子目录", formatBrowserDirectorySummary(12, 2))
        assertEquals("5 个视频", formatBrowserDirectorySummary(5, 0))
        assertEquals("3 个子目录", formatBrowserDirectorySummary(0, 3))
        assertEquals("", formatBrowserDirectorySummary(0, 0))
    }

    @Test
    fun `cleanPlayerOverlayTitle strips release noise while keeping episode brackets and rescuing all-bracket titles`() {
        assertEquals(
            "铃芽之旅",
            cleanPlayerOverlayTitle("[DBD-Raws][4K_HDR][铃芽之旅][2160P][HEVC][FLAC].mkv"),
        )
        assertEquals(
            "葬送的芙莉莲 · 01",
            cleanPlayerOverlayTitle("[ANi] 葬送的芙莉莲 [01] [1080P][Baha][WEB-DL][AAC AVC].mp4"),
        )
        assertEquals(
            "【我推的孩子】 · 25",
            cleanPlayerOverlayTitle("[LoliHouse] 【我推的孩子】 [25] [WebRip 1080p HEVC-10bit AAC].mkv"),
        )
        assertEquals(
            "01",
            cleanPlayerOverlayTitle("01.mkv"),
        )
    }
}
