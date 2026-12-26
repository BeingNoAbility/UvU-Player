package io.github.beingnoability.uvuplayer.core.media3

import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.SrtToAssConverter
import io.github.beingnoability.uvuplayer.core.subtitle.StreamingPgsRenderer
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.core.subtitle.VobsubSubtitleRenderer
import io.github.beingnoability.uvuplayer.ui.player.computeVideoContentRect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class ContainerProbeDvAndEmbeddedSubtitleTest {

    private class MemorySource(private val bytes: ByteArray) : MediaByteSource {
        override val length: Long get() = bytes.size.toLong()
        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
            if (offset >= bytes.size) return -1
            val n = count.coerceAtMost((bytes.size - offset.toInt()))
            System.arraycopy(bytes, offset.toInt(), buffer, dstOffset, n)
            return n
        }
        override fun close() = Unit
    }

    // ==================== 1. MediaContainerProbe (MKV + MP4 + Legacy) ====================

    private fun ebmlEl(id: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // Write ID big-endian (1..4 bytes)
        val idBytes = when {
            id <= 0xFFL -> byteArrayOf(id.toByte())
            id <= 0xFFFFL -> byteArrayOf((id ushr 8).toByte(), id.toByte())
            id <= 0xFFFFFFL -> byteArrayOf((id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
            else -> byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
        }
        out.write(idBytes)
        // Write VINT size (use 4-byte VINT for simplicity: 0x10xxxxxx)
        val len = payload.size
        out.write(0x10 or ((len ushr 24) and 0x0F))
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun uintBytes(value: Long, size: Int): ByteArray = ByteArray(size) { i ->
        ((value ushr ((size - 1 - i) * 8)) and 0xFF).toByte()
    }

    @Test
    fun `MKV probe detects Hi10P, DV7, ordered chapters, chapters list and Attachments via chained SeekHead`() {
        val ebmlHeader = ebmlEl(0x1A45DFA3L, ByteArray(4))

        // Tracks with V_MPEG4/ISO/AVC profile_idc=110 (Hi10P) + dvcC DV Profile 7
        val avcC = byteArrayOf(0x01, 110, 0x00, 0x28)
        val dvccPayload = byteArrayOf(0x01, 0x00, (7 shl 1).toByte(), 0x00)
        val bam = ebmlEl(
            0x41E4L,
            ebmlEl(0x41E7L, uintBytes(0x64766343L, 4)) + ebmlEl(0x41EDL, dvccPayload),
        )
        val trackEntry = ebmlEl(
            0xAEL,
            ebmlEl(0x83L, byteArrayOf(1)) +
                ebmlEl(0x86L, "V_MPEG4/ISO/AVC".toByteArray(StandardCharsets.US_ASCII)) +
                ebmlEl(0x63A2L, avcC) +
                bam,
        )
        val tracks = ebmlEl(0x1654AE6BL, trackEntry)

        // Chapters with EditionFlagOrdered=1 and ChapterDisplay "OP"
        val chapAtom = ebmlEl(
            0xB6L,
            ebmlEl(0x91L, uintBytes(90_000_000_000L, 8)) + // 90s
                ebmlEl(0x80L, ebmlEl(0x85L, "Opening".toByteArray(StandardCharsets.UTF_8))),
        )
        val edition = ebmlEl(0x45B9L, ebmlEl(0x45DDL, byteArrayOf(1)) + chapAtom)
        val chapters = ebmlEl(0x1043A770L, edition)

        // Attachments with 1 font + 1 cover image
        val fontFile = ebmlEl(
            0x61A7L,
            ebmlEl(0x466EL, "AnimeFont.ttf".toByteArray(StandardCharsets.UTF_8)) +
                ebmlEl(0x4660L, "application/x-truetype-font".toByteArray(StandardCharsets.US_ASCII)) +
                ebmlEl(0x465CL, byteArrayOf(0, 1, 0, 0, 1, 2, 3, 4)),
        )
        val coverFile = ebmlEl(
            0x61A7L,
            ebmlEl(0x466EL, "cover.jpg".toByteArray(StandardCharsets.UTF_8)) +
                ebmlEl(0x4660L, "image/jpeg".toByteArray(StandardCharsets.US_ASCII)) +
                ebmlEl(0x465CL, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())),
        )
        val attachments = ebmlEl(0x1941A469L, fontFile + coverFile)

        // Build Segment layout: SeekHead1 -> Cluster (stops linear scan!) -> SeekHead2 -> Tracks + Chapters + Attachments
        val cluster = ebmlEl(0x1F43B675L, ByteArray(16))

        // First compute exact SeekHead2 size to compute relative offsets
        fun makeSeek(id: Long, relPos: Long): ByteArray =
            ebmlEl(0x4DBBL, ebmlEl(0x53ABL, uintBytes(id, 4)) + ebmlEl(0x53ACL, uintBytes(relPos, 4)))

        val dummySh1 = ebmlEl(0x114D9B74L, makeSeek(0x114D9B74L, 0L))
        val sh2OffsetRel = (dummySh1.size + cluster.size).toLong()
        val dummySh2 = ebmlEl(
            0x114D9B74L,
            makeSeek(0x1654AE6BL, 0L) + makeSeek(0x1043A770L, 0L) + makeSeek(0x1941A469L, 0L),
        )
        val tracksRel = sh2OffsetRel + dummySh2.size
        val chaptersRel = tracksRel + tracks.size
        val attachmentsRel = chaptersRel + chapters.size

        val realSh1 = ebmlEl(0x114D9B74L, makeSeek(0x114D9B74L, sh2OffsetRel))
        val realSh2 = ebmlEl(
            0x114D9B74L,
            makeSeek(0x1654AE6BL, tracksRel) + makeSeek(0x1043A770L, chaptersRel) + makeSeek(0x1941A469L, attachmentsRel),
        )
        val segPayload = realSh1 + cluster + realSh2 + tracks + chapters + attachments
        val mkv = ebmlHeader + ebmlEl(0x18538067L, segPayload)

        val src = MemorySource(mkv)
        val probed = MediaContainerProbe.probe(src, "anime.mkv")

        assertEquals(ProbedContainerKind.MATROSKA, probed.containerKind)
        assertEquals("V_MPEG4/ISO/AVC", probed.videoCodec)
        assertTrue(probed.isHi10P)
        assertEquals(7, probed.dolbyVisionProfile)
        assertTrue(probed.hasOrderedChapters)
        assertEquals(1, probed.chapters.size)
        assertEquals("Opening", probed.chapters[0].title)
        assertEquals(90_000L, probed.chapters[0].timeMs)
        assertNotNull(probed.attachmentsOffset)
        assertNotNull(probed.attachmentsSize)

        // Verify MkvFontLoader extracts ONLY AnimeFont.ttf and skips cover.jpg
        val loadedFonts = mutableListOf<Pair<String, Int>>()
        val count = MkvFontLoader.extractFonts(
            source = src,
            attachmentsOffset = probed.attachmentsOffset!!,
            attachmentsSize = probed.attachmentsSize!!,
            isConstrainedMemory = true,
        ) { name, data -> loadedFonts += name to data.size }

        assertEquals(1, count)
        assertEquals("AnimeFont.ttf", loadedFonts[0].first)
        assertEquals(8, loadedFonts[0].second)
    }

    @Test
    fun `MKV probe detects unsupported-only audio codecs after video track without false positives`() {
        fun buildMkvWithTracks(vararg trackEntries: ByteArray): ByteArray {
            val ebmlHeader = ebmlEl(0x1A45DFA3L, ByteArray(4))
            var combinedTracks = ByteArray(0)
            for (entry in trackEntries) combinedTracks += entry
            val tracks = ebmlEl(0x1654AE6BL, combinedTracks)
            return ebmlHeader + ebmlEl(0x18538067L, tracks)
        }
        fun videoEntry(codecId: String) = ebmlEl(
            0xAEL,
            ebmlEl(0x83L, byteArrayOf(1)) + ebmlEl(0x86L, codecId.toByteArray(StandardCharsets.US_ASCII)),
        )
        fun audioEntry(codecId: String) = ebmlEl(
            0xAEL,
            ebmlEl(0x83L, byteArrayOf(2)) + ebmlEl(0x86L, codecId.toByteArray(StandardCharsets.US_ASCII)),
        )

        // Video track first, followed ONLY by unsupported audio codecs (must not short-circuit on video!)
        for (unsupportedCodec in listOf("A_WAVPACK4", "A_TTA1", "A_APE", "A_REAL/COOK")) {
            val probed = MediaContainerProbe.probe(
                MemorySource(buildMkvWithTracks(videoEntry("V_MPEGH/ISO/HEVC"), audioEntry(unsupportedCodec))),
                "rare.mkv",
            )
            assertEquals("V_MPEGH/ISO/HEVC", probed.videoCodec)
            assertTrue("Expected $unsupportedCodec-only MKV to set hasUnsupportedAudioOnly", probed.hasUnsupportedAudioOnly)
        }

        // Mixed unsupported + supported (A_AAC) -> stays on Media3
        val mixed = MediaContainerProbe.probe(
            MemorySource(buildMkvWithTracks(videoEntry("V_MPEGH/ISO/HEVC"), audioEntry("A_WAVPACK4"), audioEntry("A_AAC"))),
            "mixed.mkv",
        )
        assertFalse("Mixed MKV with supported A_AAC must not set hasUnsupportedAudioOnly", mixed.hasUnsupportedAudioOnly)

        // Silent video (0 audio tracks) -> stays on Media3
        val silent = MediaContainerProbe.probe(
            MemorySource(buildMkvWithTracks(videoEntry("V_MPEGH/ISO/HEVC"))),
            "silent.mkv",
        )
        assertFalse("Zero-audio-track MKV must not set hasUnsupportedAudioOnly", silent.hasUnsupportedAudioOnly)
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = payload.size + 8
        out.write((size ushr 24) and 0xFF)
        out.write((size ushr 16) and 0xFF)
        out.write((size ushr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(type.toByteArray(StandardCharsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun `MP4 probe walks EOF moov to detect DV Profile 5 inside dvh1 dvcC`() {
        val ftyp = mp4Box("ftyp", "isom\u0000\u0000\u0002\u0000".toByteArray(StandardCharsets.US_ASCII))
        val mdat = mp4Box("mdat", ByteArray(256))
        // dvcC child box: 2B version, byte[2] = (5 << 1)
        val dvcc = mp4Box("dvcC", byteArrayOf(0x01, 0x00, (5 shl 1).toByte(), 0x00))
        // VisualSampleEntry fixed body is 78 bytes before child boxes
        val dvh1 = mp4Box("dvh1", ByteArray(78) + dvcc)
        val stsd = mp4Box("stsd", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1) + dvh1)
        val moov = mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd)))))

        val mp4 = ftyp + mdat + moov
        val probed = MediaContainerProbe.probe(MemorySource(mp4), "movie.mp4")

        assertEquals(ProbedContainerKind.MP4, probed.containerKind)
        assertEquals("dvh1", probed.videoCodec)
        assertEquals(5, probed.dolbyVisionProfile)
        assertFalse(probed.isHi10P)
    }

    // ==================== 2. DV7 -> 8.1 / HDR10 TrackOutput Transform ====================

    @Test
    fun `DV7 sample transform strips NAL 63 and rewrites NAL 62 in both HVCC and Annex-B`() {
        val vclNal = byteArrayOf((19 shl 1).toByte(), 0x01, 0xAA.toByte(), 0xBB.toByte()) // IDR_W_RADL
        val elNal = byteArrayOf((63 shl 1).toByte(), 0x01, 0x11, 0x22)
        val rpuNal = byteArrayOf((62 shl 1).toByte(), 0x01, 0x33, 0x44)
        val convertedRpu = byteArrayOf((62 shl 1).toByte(), 0x01, 0x99.toByte())

        // HVCC 4-byte length prefixed sample
        fun hvcc(nal: ByteArray) = byteArrayOf(0, 0, 0, nal.size.toByte()) + nal
        val hvccSample = hvcc(vclNal) + hvcc(elNal) + hvcc(rpuNal)

        val dv81Hvcc = Dv7VideoTrackOutput.transformSample(
            sample = hvccSample,
            hvccLenSize = 4,
            mode = Dv7TransformMode.CONVERT_TO_DV81,
            rpuConverter = { _, _, _ -> convertedRpu },
        )
        assertArrayEquals(hvcc(vclNal) + hvcc(convertedRpu), dv81Hvcc)

        val hdr10Hvcc = Dv7VideoTrackOutput.transformSample(
            sample = hvccSample,
            hvccLenSize = 4,
            mode = Dv7TransformMode.STRIP_TO_HDR10,
            rpuConverter = { _, _, _ -> convertedRpu },
        )
        assertArrayEquals(hvcc(vclNal), hdr10Hvcc)

        // Annex-B sample
        val sc = byteArrayOf(0, 0, 0, 1)
        val annexSample = sc + vclNal + sc + elNal + sc + rpuNal
        val dv81Annex = Dv7VideoTrackOutput.transformSample(
            sample = annexSample,
            hvccLenSize = 0,
            mode = Dv7TransformMode.CONVERT_TO_DV81,
            rpuConverter = { _, _, _ -> convertedRpu },
        )
        assertArrayEquals(sc + vclNal + sc + convertedRpu, dv81Annex)
    }

    // ==================== 3. SRT / VTT -> ASS & Encoding Detection ====================

    @Test
    fun `SRT to ASS converts RGB font colors to BGR, preserves an-tags and escapes literal braces`() {
        val raw = """{\an8}<i>Hello</i> <font color="#FF3300">World</font> {literal}"""
        val ass = SrtToAssConverter.convertCueTextToAss(raw)
        assertEquals("""{\an8}{\i1}Hello{\i0} {\c&H0033FF&}World{\c} \{literal\}""", ass)

        val gbBytes = "简体中文字幕测试".toByteArray(Charset.forName("GB18030"))
        assertEquals("简体中文字幕测试", SrtToAssConverter.decodeTextBytes(gbBytes))

        val srt = """
            1
            00:01:02,500 --> 00:01:05,250
            Line 1
            Line 2
        """.trimIndent()
        val script = SrtToAssConverter.convertFullScript(srt, SubtitleStyleConfig(scale = 1.2f, color = "#FFFF00"))
        assertTrue(script.contains("[V4+ Styles]"))
        assertTrue(script.contains("Dialogue: 0,0:01:02.50,0:01:05.25,Default,,0,0,0,,Line 1\\NLine 2"))
    }

    // ==================== 4. Matroska ASS Sample Parser ====================

    @Test
    fun `Matroska ASS sample parser extracts duration and strips Dialogue timestamps for ass_process_chunk`() {
        val sample = "Dialogue: 0:01:10.50,0:01:14.75,42,0,Default,Speaker,0,0,0,,Hello, world!".toByteArray(StandardCharsets.UTF_8)
        val parsed = SubtitleEngine.parseMatroskaAssSample(sample, fallbackStartMs = 0L)
        assertNotNull(parsed)
        assertEquals(70_500L, parsed!!.startMs)
        assertEquals(4_250L, parsed.durationMs)
        assertEquals("42,0,Default,Speaker,0,0,0,,Hello, world!", String(parsed.chunkBytes, StandardCharsets.UTF_8))
    }

    @Test
    fun `Matroska embedded SRT sample parser strips cue index and timing header while extracting exact duration`() {
        val raw = "1\r\n00:00:00,000 --> 00:00:01,250\r\n[Chuckles]\r\nSecond line"
        val parsed = SubtitleEngine.parseMatroskaSrtSample(raw)
        assertNotNull(parsed)
        assertEquals(1_250L, parsed!!.durationMs)
        assertEquals("[Chuckles]\nSecond line", parsed.cueText)

        val plain = SubtitleEngine.parseMatroskaSrtSample("Plain cue text")
        assertNotNull(plain)
        assertEquals(4_000L, plain!!.durationMs)
        assertEquals("Plain cue text", plain.cueText)
    }

    // ==================== 5. Streaming PGS RLE, Binary-Search Seek & RGB-only Dimmer ====================

    @Test
    fun `PGS RLE decodes runs and HDR dimmer dims RGB without touching Alpha`() {
        // 4x2 image: row 0 = [1, 2, 2, 2], row 1 = [0, 0, 3, 0]
        val rle = byteArrayOf(
            0x01, 0x00, 0x83.toByte(), 0x02, 0x00, 0x00,
            0x00, 0x02, 0x03, 0x00, 0x01, 0x00, 0x00,
        )
        val decoded = StreamingPgsRenderer.decodeRle(rle, 4, 2)
        assertArrayEquals(byteArrayOf(1, 2, 2, 2, 0, 0, 3, 0), decoded)

        val fullWhite = StreamingPgsRenderer.ycrcbaToPremulArgb(235, 128, 128, 200, useBt709 = true, hdrDimmer = 1.0f)
        val dimmedWhite = StreamingPgsRenderer.ycrcbaToPremulArgb(235, 128, 128, 200, useBt709 = true, hdrDimmer = 0.5f)
        // Alpha MUST stay 200 (never dimmed!)
        assertEquals(200, (fullWhite ushr 24) and 0xFF)
        assertEquals(200, (dimmedWhite ushr 24) and 0xFF)
        // RGB MUST be ~half
        assertTrue(((dimmedWhite ushr 16) and 0xFF) in 120..135)
    }

    @Test
    fun `PGS external sup binary search seeks directly to nearest Epoch Start without full scan`() {
        // Build a synthetic .sup stream with 200 Epoch Start display sets spanning 0..199 seconds
        val out = ByteArrayOutputStream()
        fun writePgSeg(ptsSec: Int, segType: Int, payload: ByteArray) {
            val pts90k = ptsSec.toLong() * 90_000L
            out.write(0x50); out.write(0x47)
            out.write(((pts90k ushr 24) and 0xFF).toInt())
            out.write(((pts90k ushr 16) and 0xFF).toInt())
            out.write(((pts90k ushr 8) and 0xFF).toInt())
            out.write((pts90k and 0xFF).toInt())
            out.write(0); out.write(0); out.write(0); out.write(0) // DTS
            out.write(segType)
            out.write((payload.size ushr 8) and 0xFF)
            out.write(payload.size and 0xFF)
            out.write(payload)
        }
        val pcsEpochPayload = byteArrayOf(
            0x07, 0x80.toByte(), // 1920
            0x04, 0x38,          // 1080
            0x10,                // frame rate
            0x00, 0x01,          // comp num
            0x80.toByte(),       // Epoch Start
            0x00, 0x00, 0x00,    // palette update, palette id, 0 objects
        )
        val offsetsBySec = LongArray(200)
        for (sec in 0 until 200) {
            offsetsBySec[sec] = out.size().toLong()
            writePgSeg(sec, 0x16, pcsEpochPayload)
            writePgSeg(sec, 0x80, ByteArray(0))
        }

        val renderer = StreamingPgsRenderer()
        val src = MemorySource(out.toByteArray())
        val foundOff = renderer.binarySearchSupOffsetLocked(src, 123_500L)
        assertTrue("Expected offset near 123s (${offsetsBySec[123]}), got $foundOff", foundOff in offsetsBySec[100]..offsetsBySec[123])

        // 回归验证：allowExternalIo = false（主线程渲染路径）绝不调用 MediaByteSource.readAt()
        var readCalls = 0
        val countingSource = object : MediaByteSource {
            override val length: Long = out.size().toLong()
            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
                readCalls++
                return src.readAt(offset, buffer, dstOffset, count)
            }
            override fun close() = Unit
        }
        renderer.attachExternalSup(countingSource)
        assertTrue(renderer.needsExternalPrefetch(5_000L))
        assertNull(renderer.getFrameAt(5_000L, hdrDimmer = 1.0f, allowExternalIo = false))
        assertEquals("Main-thread getFrameAt(allowExternalIo=false) must never touch MediaByteSource", 0, readCalls)

        assertTrue(renderer.prefetchExternalTo(5_000L))
        assertTrue("Background prefetch should have read from MediaByteSource", readCalls > 0)
        val readsAfterPrefetch = readCalls
        val frame = renderer.getFrameAt(5_000L, hdrDimmer = 1.0f, allowExternalIo = false)
        assertNotNull("Cached PGS display set should be returned purely from memory", frame)
        assertEquals("No extra reads allowed during main-thread cache hit", readsAfterPrefetch, readCalls)
        renderer.close()
    }

    // ==================== 6. VobSub .idx Parser & Sibling .idx+.sub Pairing ====================

    @Test
    fun `VobSub idx parser extracts palette, size, delay and sorted cues`() {
        val idx = """
            size: 720x480
            palette: 000000, ffffff, 808080, ff0000, 00ff00, 0000ff, ffff00, 00ffff, ff00ff, 111111, 222222, 333333, 444444, 555555, 666666, 777777
            delay: 00:00:00:500
            timestamp: 00:00:10:000, filepos: 000000800
            timestamp: 00:00:05:000, filepos: 000000000
        """.trimIndent()
        val parsed = VobsubSubtitleRenderer.parseIdx(idx)
        assertEquals(720, parsed.width)
        assertEquals(480, parsed.height)
        assertEquals(0xFFFFFF, parsed.paletteRgb[1])
        assertEquals(2, parsed.cues.size)
        assertEquals(5_500L, parsed.cues[0].ptsMs)
        assertEquals(0L, parsed.cues[0].filePos)
        assertEquals(10_500L, parsed.cues[1].ptsMs)
        assertEquals(0x800L, parsed.cues[1].filePos)
    }

    @Test
    fun `SiblingSubtitleMatcher hides companion sub when idx exists and resolves pair`() {
        val entries = listOf(
            MediaEntry("Movie.mkv", "/Movie.mkv", isDirectory = false),
            MediaEntry("Movie.idx", "/Movie.idx", isDirectory = false),
            MediaEntry("Movie.sub", "/Movie.sub", isDirectory = false),
            MediaEntry("Movie.chs.ass", "/Movie.chs.ass", isDirectory = false),
        )
        val auto = SiblingSubtitleMatcher.automaticCandidates(entries, "Movie.mkv", "sc")
        assertEquals(listOf("Movie.chs.ass", "Movie.idx"), auto.map { it.name })
        assertEquals("Movie.sub", SiblingSubtitleMatcher.findCompanionSubEntry(entries, "Movie.idx")?.name)
    }

    // ==================== 7. Video Content Rect Geometry ====================

    @Test
    fun `computeVideoContentRect handles letterbox, FILL negative margins, SAR and 90deg rotation`() {
        // 1920x800 scope movie on 1920x1080 TV in FIT -> letterboxed top/bottom by 140px
        val fit = computeVideoContentRect(1920, 1080, 1920, 800, aspectMode = VideoAspectMode.FIT)
        assertEquals(0f, fit.left, 0.5f)
        assertEquals(140f, fit.top, 0.5f)
        assertEquals(1920f, fit.width, 0.5f)
        assertEquals(800f, fit.height, 0.5f)

        // Same movie in FILL -> height=1080, width=2592 -> left=-336 (negative horizontal margins!)
        val fill = computeVideoContentRect(1920, 1080, 1920, 800, aspectMode = VideoAspectMode.FILL)
        assertTrue(fill.left < -300f)
        assertEquals(0f, fill.top, 0.5f)
        assertEquals(1080f, fill.height, 0.5f)

        // Vertical 1080x1920 (1920x1080 rotated 90deg) in 1920x1080 container
        val rot = computeVideoContentRect(1920, 1080, 1920, 1080, rotationDegrees = 90, aspectMode = VideoAspectMode.FIT)
        assertEquals(1080f, rot.height, 0.5f)
        assertEquals(607.5f, rot.width, 1.0f)
    }
}
