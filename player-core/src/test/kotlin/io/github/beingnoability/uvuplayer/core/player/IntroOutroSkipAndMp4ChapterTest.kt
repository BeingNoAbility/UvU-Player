package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.media3.Media3TrackAndStatsMapper
import io.github.beingnoability.uvuplayer.core.media3.MediaContainerProbe
import io.github.beingnoability.uvuplayer.core.media3.Mp4ChapterProbe
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class IntroOutroSkipAndMp4ChapterTest {

    private class MemoryByteSource(private val bytes: ByteArray) : MediaByteSource {
        var totalBytesRead: Int = 0
            private set

        override val length: Long get() = bytes.size.toLong()

        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
            if (offset < 0L || offset >= bytes.size) return -1
            val n = count.coerceAtMost(bytes.size - offset.toInt())
            System.arraycopy(bytes, offset.toInt(), buffer, dstOffset, n)
            totalBytesRead += n
            return n
        }

        override fun close() = Unit
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    private fun writeU64(out: ByteArrayOutputStream, value: Long) {
        writeU32(out, (value ushr 32) and 0xFFFFFFFFL)
        writeU32(out, value and 0xFFFFFFFFL)
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeU32(out, (payload.size + 8).toLong())
        out.write(type.toByteArray(StandardCharsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildChplPayload(
        version: Int,
        entries: List<Pair<Long, String>>,
        declaredCountOverride: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(version and 0xFF)
        out.write(0); out.write(0); out.write(0) // flags
        if (version == 1) {
            writeU32(out, 0L) // reserved
        }
        val count = declaredCountOverride ?: entries.size
        out.write(count and 0xFF)
        for ((ts100ns, title) in entries) {
            writeU64(out, ts100ns)
            val titleBytes = title.toByteArray(StandardCharsets.UTF_8)
            out.write(titleBytes.size.coerceAtMost(255))
            out.write(titleBytes, 0, titleBytes.size.coerceAtMost(255))
        }
        return out.toByteArray()
    }

    // ==================== 1. Bounded MP4 Chapter Probe (M4-09 anchors) ====================

    @Test
    fun `MP4 probe parses Nero udta chpl version 1 chapters sorted and deduplicated alongside video codec`() {
        val chplPayload = buildChplPayload(
            version = 1,
            entries = listOf(
                1_260_000_000L * 10L to "片尾 ED",      // 21:00 -> 1_260_000 ms
                0L to "Intro",                           // 00:00
                900_000_000L to "OP 主题歌",             // 01:30 -> 90_000 ms
                900_000_000L to "Duplicate OP",          // same ts -> deduplicated
                1_800_000_000L to "",                    // 03:00 -> blank title gets fallback
            ),
        )
        val udta = mp4Box("udta", mp4Box("chpl", chplPayload))
        val avc1 = mp4Box("avc1", ByteArray(78))
        val stsd = mp4Box("stsd", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1) + avc1)
        val trak = mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd))))
        val moov = mp4Box("moov", trak + udta)
        val ftyp = mp4Box("ftyp", "isom\u0000\u0000\u0002\u0000".toByteArray(StandardCharsets.US_ASCII))

        val probed = MediaContainerProbe.probe(MemoryByteSource(ftyp + moov), "anime.mp4")
        assertEquals(ProbedContainerKind.MP4, probed.containerKind)
        assertEquals("avc1", probed.videoCodec)
        assertEquals(4, probed.chapters.size)
        assertEquals(0L, probed.chapters[0].timeMs)
        assertEquals("Intro", probed.chapters[0].title)
        assertEquals(90_000L, probed.chapters[1].timeMs)
        assertEquals("OP 主题歌", probed.chapters[1].title)
        assertEquals(180_000L, probed.chapters[2].timeMs)
        assertEquals("Chapter 3", probed.chapters[2].title)
        assertEquals(1_260_000L, probed.chapters[3].timeMs)
        assertEquals("片尾 ED", probed.chapters[3].title)
    }

    @Test
    fun `chpl version 0 and truncated short reads return valid prefix safely`() {
        val full = buildChplPayload(
            version = 0,
            entries = listOf(
                0L to "Opening",
                900_000_000L to "Main Part",
                12_000_000_000L to "Ending",
            ),
        )
        val parsedFull = Mp4ChapterProbe.parseChplPayload(full)
        assertEquals(3, parsedFull.size)
        assertEquals("Opening", parsedFull[0].title)
        assertEquals(90_000L, parsedFull[1].timeMs)
        assertEquals(1_200_000L, parsedFull[2].timeMs)

        // Truncate midway through entry 3's title
        val truncated = full.copyOf(full.size - 3)
        val parsedTruncated = Mp4ChapterProbe.parseChplPayload(truncated)
        assertEquals(2, parsedTruncated.size)
        assertEquals("Opening", parsedTruncated[0].title)
        assertEquals("Main Part", parsedTruncated[1].title)
    }

    @Test
    fun `MP4 chapter probe strictly rejects zero-size, sub-header, overflow boxes and caps chapter count`() {
        // 1. boxSize == 0 inside udta must terminate immediately without hanging
        val zeroBox = byteArrayOf(0, 0, 0, 0, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte())
        val zeroSrc = MemoryByteSource(zeroBox)
        assertEquals(emptyList<ChapterInfo>(), Mp4ChapterProbe.parseUdtaChapters(zeroSrc, 0L, zeroBox.size.toLong()))

        // 2. boxSize < hdrLen (size = 4 for 8-byte header) must terminate immediately without looping
        val subHeaderBox = byteArrayOf(0, 0, 0, 4, 'c'.code.toByte(), 'h'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte())
        val subHeaderSrc = MemoryByteSource(subHeaderBox)
        assertEquals(emptyList<ChapterInfo>(), Mp4ChapterProbe.parseUdtaChapters(subHeaderSrc, 0L, subHeaderBox.size.toLong()))
        assertTrue("Malformed sub-header box must not loop", subHeaderSrc.totalBytesRead <= 16)

        // 3. 64-bit boxSize < 16 header length and signed negative 64-bit overflow must reject safely
        val badExt64 = ByteArrayOutputStream().apply {
            writeU32(this, 1L)
            write("chpl".toByteArray(StandardCharsets.US_ASCII))
            writeU64(this, 12L)
        }.toByteArray()
        assertEquals(emptyList<ChapterInfo>(), Mp4ChapterProbe.parseUdtaChapters(MemoryByteSource(badExt64), 0L, badExt64.size.toLong()))

        val overflowExt64 = ByteArrayOutputStream().apply {
            writeU32(this, 1L)
            write("chpl".toByteArray(StandardCharsets.US_ASCII))
            writeU64(this, -1L)
        }.toByteArray()
        assertEquals(emptyList<ChapterInfo>(), Mp4ChapterProbe.parseUdtaChapters(MemoryByteSource(overflowExt64), 0L, overflowExt64.size.toLong()))

        // 4. Entry count > MAX_CHAPTER_COUNT (200 entries) strictly capped at 128
        val entries200 = (0 until 200).map { idx -> (idx.toLong() * 10_000_000L) to "Ch $idx" }
        val bigChpl = buildChplPayload(version = 1, entries = entries200, declaredCountOverride = 200)
        val capped = Mp4ChapterProbe.parseChplPayload(bigChpl)
        assertEquals(Mp4ChapterProbe.MAX_CHAPTER_COUNT, capped.size)
        assertEquals(0L, capped.first().timeMs)
        assertEquals(127_000L, capped.last().timeMs)

        // 5. Negative timestamp rejected cleanly
        val negChpl = buildChplPayload(
            version = 1,
            entries = listOf(-50_000_000L to "Corrupt", 300_000_000L to "Valid"),
        )
        val parsedNeg = Mp4ChapterProbe.parseChplPayload(negChpl)
        assertEquals(1, parsedNeg.size)
        assertEquals(30_000L, parsedNeg[0].timeMs)
        assertEquals("Valid", parsedNeg[0].title)
    }

    @Test
    fun `MP4 chapter probe bounds total read bytes and nesting depth`() {
        // Build nested udta chain deeper than MAX_MP4_BOX_DEPTH (12)
        val leafChpl = mp4Box("chpl", buildChplPayload(1, listOf(0L to "Deep")))
        var nested = leafChpl
        repeat(Mp4ChapterProbe.MAX_MP4_BOX_DEPTH + 3) {
            nested = mp4Box("udta", nested)
        }
        val nestedChapters = Mp4ChapterProbe.parseUdtaChapters(MemoryByteSource(nested), 0L, nested.size.toLong())
        assertEquals(emptyList<ChapterInfo>(), nestedChapters)

        // Oversized chpl payload respects MAX_UDTA_READ_BYTES budget
        val hugePayload = ByteArray(Mp4ChapterProbe.MAX_UDTA_READ_BYTES + 32 * 1024)
        val hugeBox = mp4Box("chpl", hugePayload)
        val src = MemoryByteSource(hugeBox)
        Mp4ChapterProbe.parseUdtaChapters(src, 0L, hugeBox.size.toLong())
        assertTrue(
            "Expected bounded read <= MAX_UDTA_READ_BYTES + 32, got ${src.totalBytesRead}",
            src.totalBytesRead <= Mp4ChapterProbe.MAX_UDTA_READ_BYTES + 32,
        )
    }

    @Test
    fun `MP4 probe shares udta read budget and caps visited udta boxes to 4`() {
        val ftyp = mp4Box("ftyp", "isom\u0000\u0000\u0002\u0000".toByteArray(StandardCharsets.US_ASCII))
        // 8 oversized udta boxes each containing a large bogus chpl box -> total read must stay within 2 MiB budget
        val bogusChpl = mp4Box("chpl", ByteArray(600 * 1024))
        val bombUdta = mp4Box("udta", bogusChpl)
        val bombOut = ByteArrayOutputStream()
        repeat(8) { bombOut.write(bombUdta) }
        val bombMp4 = ftyp + mp4Box("moov", bombOut.toByteArray())
        val bombSrc = MemoryByteSource(bombMp4)
        val bombProbed = MediaContainerProbe.probe(bombSrc, "bomb.mp4")
        assertEquals(ProbedContainerKind.MP4, bombProbed.containerKind)
        assertTrue(
            "Total read across multiple udta boxes must stay bounded <= MAX_TOTAL_READ_BYTES + 4096, got ${bombSrc.totalBytesRead}",
            bombSrc.totalBytesRead <= Mp4ChapterProbe.MAX_TOTAL_READ_BYTES + 4096,
        )

        // 4 empty udta boxes before a 5th valid chpl udta -> 5th udta is skipped (cap = 4)
        val validChpl = mp4Box("chpl", buildChplPayload(1, listOf(0L to "Opening")))
        val emptyUdta = mp4Box("udta", mp4Box("free", ByteArray(16)))
        val fifthUdtaMp4 = ftyp + mp4Box("moov", emptyUdta + emptyUdta + emptyUdta + emptyUdta + mp4Box("udta", validChpl))
        val fifthProbed = MediaContainerProbe.probe(MemoryByteSource(fifthUdtaMp4), "five.mp4")
        assertEquals(emptyList<ChapterInfo>(), fifthProbed.chapters)

        // 3 empty udta boxes before a 4th valid chpl udta -> 4th udta is still parsed
        val fourthUdtaMp4 = ftyp + mp4Box("moov", emptyUdta + emptyUdta + emptyUdta + mp4Box("udta", validChpl))
        val fourthProbed = MediaContainerProbe.probe(MemoryByteSource(fourthUdtaMp4), "four.mp4")
        assertEquals(1, fourthProbed.chapters.size)
        assertEquals("Opening", fourthProbed.chapters[0].title)

        // Two 1.1 MiB udta boxes exhaust the shared 2 MiB budget -> 3rd udta is skipped even though udtaCount < 4
        val bigUdta = mp4Box("udta", mp4Box("free", ByteArray(1_100_000)))
        val budgetExhaustedMp4 = ftyp + mp4Box("moov", bigUdta + bigUdta + mp4Box("udta", validChpl))
        val budgetProbed = MediaContainerProbe.probe(MemoryByteSource(budgetExhaustedMp4), "exhausted.mp4")
        assertEquals(emptyList<ChapterInfo>(), budgetProbed.chapters)
    }

    // ==================== 2. Intro/Outro Skip Policy & Anti-Rewind StateMachine (M6-09) ====================

    @Test
    fun `resolveSkipSegments prioritizes manual folder prefs over chapters and filters false positives`() {
        val durMs = 24 * 60_000L // 24 min
        val chapters = listOf(
            ChapterInfo(0, "前情提要", 0L),
            ChapterInfo(1, "OP主题曲", 30_000L),
            ChapterInfo(2, "Stop the Attack", 120_000L), // false positive for "op"
            ChapterInfo(3, "Edited Cut", 960_000L),      // false positive for "ed"
            ChapterInfo(4, "ED主题曲", 1_290_000L),      // 21:30 .. 23:00 (90s)
            ChapterInfo(5, "下集预告", 1_380_000L),       // 23:00 .. 24:00 (60s)
        )

        // Chapter-only resolution
        val fromChapters = IntroOutroSkipPolicy.resolveSkipSegments(chapters, durMs, folderPrefs = null)
        assertEquals(4, fromChapters.size)
        assertEquals(SkipSegmentKind.RECAP, fromChapters[0].kind)
        assertEquals(SkipSegmentKind.INTRO, fromChapters[1].kind)
        assertEquals(30_000L, fromChapters[1].startMs)
        assertEquals(120_000L, fromChapters[1].endMs)
        assertEquals(SkipSegmentKind.OUTRO, fromChapters[2].kind)
        assertEquals(1_290_000L, fromChapters[2].startMs)
        assertEquals(1_380_000L, fromChapters[2].endMs)
        assertEquals(SkipSegmentKind.PREVIEW, fromChapters[3].kind)

        // Manual folder prefs override chapter INTRO and OUTRO while preserving RECAP & PREVIEW
        val folderPrefs = FolderPlaybackPrefs(
            folderKey = "webdav:c1:/Anime",
            introSkipSec = 95,
            outroSkipSec = 100,
        )
        val merged = IntroOutroSkipPolicy.resolveSkipSegments(chapters, durMs, folderPrefs)
        val intros = merged.filter { it.kind == SkipSegmentKind.INTRO }
        val outros = merged.filter { it.kind == SkipSegmentKind.OUTRO }
        assertEquals(1, intros.size)
        assertTrue(intros[0].isManual)
        assertEquals(0L, intros[0].startMs)
        assertEquals(95_000L, intros[0].endMs)
        assertEquals(1, outros.size)
        assertTrue(outros[0].isManual)
        assertEquals(durMs - 100_000L, outros[0].startMs)
        assertEquals(durMs, outros[0].endMs)
        assertEquals(1, merged.count { it.kind == SkipSegmentKind.RECAP })
        assertEquals(1, merged.count { it.kind == SkipSegmentKind.PREVIEW })
    }

    @Test
    fun `resolveSkipSegments rejects out-of-window chapters and invalid manual bounds`() {
        val durMs = 1_000_000L
        val badChapters = listOf(
            ChapterInfo(0, "OP", 0L),                 // only 5s -> too short (< 15s)
            ChapterInfo(1, "Part A", 5_000L),
            ChapterInfo(2, "Opening", 500_000L),      // at 50% -> too late (> 35%)
            ChapterInfo(3, "Ending", 590_000L),       // at 59% -> too early (< 65%)
            ChapterInfo(4, "Credits", 680_000L),      // 320s -> too long (> 300s)
        )
        assertEquals(emptyList<SkipSegment>(), IntroOutroSkipPolicy.resolveSkipSegments(badChapters, durMs, null))

        // Manual intro >= 50% of short 120s clip is ignored
        val shortDurMs = 120_000L
        val invalidManual = FolderPlaybackPrefs(folderKey = "local:path:/v", introSkipSec = 60, outroSkipSec = 60)
        assertEquals(emptyList<SkipSegment>(), IntroOutroSkipPolicy.resolveSkipSegments(emptyList(), shortDurMs, invalidManual))
    }

    @Test
    fun `SkipSegmentStateMachine auto-skips once and anti-rewind latch prevents second skip on rewind`() {
        val intro = SkipSegment("chapter:intro:0:90000", SkipSegmentKind.INTRO, 0L, 90_000L, isManual = false)
        val recap = SkipSegment("chapter:recap:90000:120000", SkipSegmentKind.RECAP, 90_000L, 120_000L, isManual = false)
        val segments = listOf(intro, recap)
        val sm = SkipSegmentStateMachine()
        sm.reset(loadId = 1L)

        // Guard checks: paused / seeking / !resumeReady / abLoopActive / scrubbing MUST NEVER auto-skip
        val blockedCtx = SkipEvaluationContext(
            positionMs = 10_000L, segments = segments, autoSkipIntro = true, autoSkipOutro = true,
            isPlaying = false, isSeeking = false, resumeReady = true, abLoopActive = false, isUserScrubbing = false,
        )
        assertNull(sm.evaluate(blockedCtx).autoSkipTarget)
        assertNull(sm.evaluate(blockedCtx.copy(isPlaying = true, isSeeking = true)).autoSkipTarget)
        assertNull(sm.evaluate(blockedCtx.copy(isPlaying = true, resumeReady = false)).autoSkipTarget)
        assertNull(sm.evaluate(blockedCtx.copy(isPlaying = true, abLoopActive = true)).autoSkipTarget)
        assertNull(sm.evaluate(blockedCtx.copy(isPlaying = true, isUserScrubbing = true)).autoSkipTarget)

        // First valid entry triggers auto-skip once
        val activeCtx = blockedCtx.copy(isPlaying = true)
        val firstEval = sm.evaluate(activeCtx)
        assertNotNull(firstEval.autoSkipTarget)
        assertEquals(intro.id, firstEval.autoSkipTarget?.id)

        // User rewinds back into already-skipped intro -> MUST NOT auto-skip a second time (M6-09 killer!)
        val secondEvalWithoutOnSeek = sm.evaluate(activeCtx.copy(positionMs = 5_000L))
        assertNull("Re-entering auto-skipped intro must never auto-skip again", secondEvalWithoutOnSeek.autoSkipTarget)
        sm.onUserSeek(5_000L, segments)
        val secondEvalAfterSeek = sm.evaluate(activeCtx.copy(positionMs = 5_000L))
        assertNull(secondEvalAfterSeek.autoSkipTarget)

        // RECAP never auto-skips even with autoSkipIntro/Outro enabled, only shows manual pill
        val recapEval = sm.evaluate(activeCtx.copy(positionMs = 95_000L))
        assertNull(recapEval.autoSkipTarget)
        assertEquals(recap.id, recapEval.activePillSegment?.id)

        // Dismiss hides pill permanently for this load
        sm.markDismissed(recap.id)
        assertNull(sm.evaluate(activeCtx.copy(positionMs = 96_000L)).activePillSegment)

        // New episode loadId resets latches cleanly
        sm.reset(loadId = 2L)
        val newEpEval = sm.evaluate(activeCtx.copy(positionMs = 10_000L))
        assertEquals(intro.id, newEpEval.autoSkipTarget?.id)
    }

    // ==================== 3. Friendly Multi-Video Track Label ====================

    @Test
    fun `formatVideoTrackDisplayLabel produces compact resolution bitrate codec label without duplicates`() {
        assertEquals(
            "1080p · 4.2 Mbps · hevc",
            Media3TrackAndStatsMapper.formatVideoTrackDisplayLabel(
                label = null,
                width = 1920,
                height = 1080,
                bitrate = 4_200_000,
                codec = "hevc",
            ),
        )
        assertEquals(
            "Main 2160p · 850 kbps · av1",
            Media3TrackAndStatsMapper.formatVideoTrackDisplayLabel(
                label = "Main 2160p",
                width = 3840,
                height = 2160,
                bitrate = 850_000,
                codec = "av1",
            ),
        )
    }
}
