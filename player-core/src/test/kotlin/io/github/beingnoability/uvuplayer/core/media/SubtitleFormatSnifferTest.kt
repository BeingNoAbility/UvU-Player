package io.github.beingnoability.uvuplayer.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleFormatSnifferTest {

    @Test
    fun `normalizeSafeExtension and extractKnownSubtitleExtension enforce strict allowlist`() {
        assertEquals("ass", SubtitleFormatSniffer.normalizeSafeExtension(".ASS", requireKnownSubtitle = true))
        assertEquals("srt", SubtitleFormatSniffer.normalizeSafeExtension("srt", requireKnownSubtitle = true))
        assertNull(SubtitleFormatSniffer.normalizeSafeExtension("eng", requireKnownSubtitle = true))
        assertNull(SubtitleFormatSniffer.normalizeSafeExtension("../ass", requireKnownSubtitle = false))
        assertNull(SubtitleFormatSniffer.normalizeSafeExtension("toolongext", requireKnownSubtitle = false))

        assertNull(SubtitleFormatSniffer.extractKnownSubtitleExtension("Chs.Eng"))
        assertNull(SubtitleFormatSniffer.extractKnownSubtitleExtension("Chinese (Simplified)"))
        assertEquals("ass", SubtitleFormatSniffer.extractKnownSubtitleExtension("Sample.Movie.2024.1080p.ass"))
        assertEquals("sup", SubtitleFormatSniffer.extractKnownSubtitleExtension("movie.chs.SUP"))
        assertEquals("idx", SubtitleFormatSniffer.extractKnownSubtitleExtension("movie.idx"))
    }

    @Test
    fun `isValidSubtitlePayload recognizes BOM-prefixed ASS, SSA, SRT, VTT, SUP, IDX and SUB`() {
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())

        val assBytes = utf8Bom + "[Script Info]\nTitle: Demo\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hi\n".toByteArray(Charsets.UTF_8)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(assBytes, "ass"))
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(assBytes, "ssa"))

        val utf16LeAss = utf16LeBom + "[Script Info]\nScriptType: v4.00+\n".toByteArray(Charsets.UTF_16LE)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(utf16LeAss, "ass"))

        val utf16BeSrt = utf16BeBom + "1\n00:00:01,000 --> 00:00:03,000\nHello\n".toByteArray(Charsets.UTF_16BE)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(utf16BeSrt, "srt"))

        val unmarkedUtf16LeSrt = "1\n00:00:01,000 --> 00:00:03,000\nHello\n".toByteArray(Charsets.UTF_16LE)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(unmarkedUtf16LeSrt, "srt"))

        val vttBytes = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHi\n".toByteArray(Charsets.UTF_8)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(vttBytes, "vtt"))

        val supBytes = byteArrayOf(0x50, 0x47, 0x00, 0x01, 0x02, 0x03)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(supBytes, "sup"))
        assertFalse(SubtitleFormatSniffer.isValidSubtitlePayload("<html>not pgs</html>".toByteArray(), "sup"))

        val idxBytes = "# VobSub index file, v7 (do not modify this line!)\nsize: 1920x1080\n".toByteArray(Charsets.UTF_8)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(idxBytes, "idx"))

        val mpegPsSub = byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte(), 0x44, 0x00)
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload(mpegPsSub, "sub"))
        assertTrue(SubtitleFormatSniffer.isValidSubtitlePayload("{100}{200}Hello MicroDVD".toByteArray(), "sub"))
    }

    @Test
    fun `isValidSubtitlePayload and sniffSubtitleExtension reject HTML and JSON soft-404 error pages`() {
        val html404 = "<!DOCTYPE html><html><head><title>404 Not Found</title></head><body>Not Found</body></html>".toByteArray()
        val jsonError = """{"code":404,"error":"Not Found","message":"--> not a subtitle"}""".toByteArray()

        assertFalse(SubtitleFormatSniffer.isValidSubtitlePayload(html404, "ass"))
        assertFalse(SubtitleFormatSniffer.isValidSubtitlePayload(html404, "srt"))
        assertFalse(SubtitleFormatSniffer.isValidSubtitlePayload(jsonError, "srt"))
        assertNull(SubtitleFormatSniffer.sniffSubtitleExtension(html404, declaredExt = "ass"))
        assertNull(SubtitleFormatSniffer.sniffSubtitleExtension(jsonError, declaredExt = "srt"))

        // Mislabeled .srt containing real ASS header is corrected to "ass"
        val realAss = "[Script Info]\nScriptType: v4.00+\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Test".toByteArray()
        assertEquals("ass", SubtitleFormatSniffer.sniffSubtitleExtension(realAss, declaredExt = "srt"))
    }

    @Test
    fun `isValidSidecarPayload validates XML and danmaku JSON while rejecting HTML error pages`() {
        assertTrue(SubtitleFormatSniffer.isValidSidecarPayload("<?xml version=\"1.0\"?><i><d p=\"1,1,25,16777215\">hi</d></i>".toByteArray(), ".xml"))
        assertTrue(SubtitleFormatSniffer.isValidSidecarPayload("""{"comments":[{"p":"1,1,16777215","m":"hi"}]}""".toByteArray(), ".danmaku.json"))
        assertTrue(SubtitleFormatSniffer.isValidSidecarPayload("""[{"time":1.2,"text":"hi"}]""".toByteArray(), ".json"))

        val html = "<html><body>404 Not Found</body></html>".toByteArray()
        assertFalse(SubtitleFormatSniffer.isValidSidecarPayload(html, ".xml"))
        assertFalse(SubtitleFormatSniffer.isValidSidecarPayload(html, ".danmaku.json"))
        assertFalse(SubtitleFormatSniffer.isValidSidecarPayload("""{"error":"unauthorized"}""".toByteArray(), ".danmaku.json"))
    }

    @Test
    fun `SiblingFileNameResolver prioritizes real URL or path filename over pretty title and strips secrets`() {
        assertEquals(
            "Sample.Movie.2024.1080p.BluRay.REMUX.mkv",
            SiblingFileNameResolver.resolveSiblingFileName(
                playUrl = "http://127.0.0.1:18080/SMB/12/Sample.Movie.2024.1080p.BluRay.REMUX.mkv?token=secret#t=10",
                contentUri = null,
                fallbackTitle = "Sample Pretty Title",
                contentResolver = null,
            ),
        )
        assertEquals(
            "[SubGroup] Show+01 (1080p).mkv",
            SiblingFileNameResolver.extractFileNameFromUrlOrPath(
                "https://cdn.example.com/Anime/%5BSubGroup%5D%20Show+01%20(1080p).mkv?sig=abc",
            ),
        )
        assertEquals(
            "ep01.mkv",
            SiblingFileNameResolver.extractFileNameFromUrlOrPath(
                "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fep01.mkv",
            ),
        )
        // Rejects traversal / path separator in fallback title
        assertNull(SiblingFileNameResolver.sanitizeFileNameCandidate("../secret.mkv"))
        assertNull(SiblingFileNameResolver.sanitizeFileNameCandidate("a/b.mkv"))
        assertNull(SiblingFileNameResolver.sanitizeFileNameCandidate(".."))
    }
}
