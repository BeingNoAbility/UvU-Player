package io.github.beingnoability.uvuplayer.core

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.TrackOutput
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LoopbackRangeBridge
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackLocator
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import io.github.beingnoability.uvuplayer.core.media3.DelayAudioProcessor
import io.github.beingnoability.uvuplayer.core.media3.Dv7TransformMode
import io.github.beingnoability.uvuplayer.core.media3.Dv7VideoTrackOutput
import io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine
import io.github.beingnoability.uvuplayer.core.media3.MediaContainerProbe
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.core.player.MpvConfigSpec
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.NativeMpv
import io.github.beingnoability.uvuplayer.core.player.NativeMpvEventSink
import io.github.beingnoability.uvuplayer.core.player.NativeMpvFactory
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.core.subtitle.StreamingPgsRenderer
import io.github.beingnoability.uvuplayer.core.subtitle.VobsubSubtitleRenderer
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession
import io.github.beingnoability.uvuplayer.ui.player.EpisodeLoader
import io.github.beingnoability.uvuplayer.ui.player.selectBestDisplayModeForFps
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class AuditRemediationRegressionTest {

    // ==================== P0 #2: HttpRangeByteSource HTTP 200 OOM Guard ====================

    @Test
    fun `HttpRangeByteSource fails fast on HTTP 200 for non-zero offset and bounds prefix at offset 0`() {
        val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val port = server.localPort
        val totalSentBytes = AtomicInteger(0)
        val serverThread = Thread {
            repeat(2) {
                val s = runCatching { server.accept() }.getOrNull() ?: return@Thread
                runCatching {
                    s.use { sock ->
                        sock.sendBufferSize = 32 * 1024
                        val reader = sock.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = sock.getOutputStream()
                        // Pretend to serve a 100 MiB file ignoring Range header
                        val header = "HTTP/1.1 200 OK\r\nContent-Length: 104857600\r\nConnection: close\r\n\r\n"
                        out.write(header.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        val chunk = ByteArray(16 * 1024) { 0x5A }
                        repeat(6400) {
                            out.write(chunk)
                            totalSentBytes.addAndGet(chunk.size)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = OkHttpClient.Builder().build()
            val src = HttpRangeByteSource(client, "http://127.0.0.1:$port/huge.mkv")
            // 1. Offset > 0 on 200 OK must throw IOException immediately without buffering 100 MiB
            try {
                src.readAt(4096L, ByteArray(1024))
                fail("Expected IOException when server returns 200 OK for non-zero offset")
            } catch (expected: IOException) {
                assertTrue(expected.message.orEmpty().contains("200 OK"))
            }

            // 2. Offset == 0 on 200 OK must read bounded prefix (<= 128 KiB) and cancel early
            val dst = ByteArray(1024)
            val n = src.readAt(0L, dst, 0, dst.size)
            assertEquals(1024, n)
            assertEquals(0x5A.toByte(), dst[0])
            assertEquals(104857600L, src.length)
            val cacheField = HttpRangeByteSource::class.java.getDeclaredField("cacheData").apply { isAccessible = true }
            val cached = cacheField.get(src) as ByteArray
            assertTrue("JVM cache must stay <= 128 KiB (was ${cached.size})", cached.size <= 128 * 1024)
            assertTrue("Should abort stream well before 100 MiB (sent=${totalSentBytes.get()})", totalSentBytes.get() < 32 * 1024 * 1024)
            src.close()
        } finally {
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }

    // ==================== P0 #4: Dv7VideoTrackOutput offset > 0 + seek + isAvailable ====================

    @Test
    fun `Dv7VideoTrackOutput slices exact size with offset greater than 0 and clears on seek`() {
        val emitted = ArrayList<ByteArray>()
        val fakeDelegate = object : TrackOutput {
            val accum = ByteArrayOutputStream()
            override fun format(format: Format) = Unit
            override fun sampleData(input: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int = 0
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                accum.write(data.data, data.position, length)
                data.skipBytes(length)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                emitted += accum.toByteArray()
                accum.reset()
            }
        }

        val out = Dv7VideoTrackOutput(
            delegate = fakeDelegate,
            mode = Dv7TransformMode.STRIP_TO_HDR10,
            rpuConverter = { _, _, _ -> null },
        )
        out.format(
            Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs("dvhe.07.06")
                .build(),
        )

        // Frame 1 (Annex-B IDR NAL 19 = 0x26 0x01 + payload) + 6 bytes lookahead belonging to Frame 2
        val frame1 = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x11, 0x22)
        val frame2Head = byteArrayOf(0, 0, 0, 1, 0x02, 0x01)
        val frame2Tail = byteArrayOf(0x33, 0x44)
        val pushed1 = frame1 + frame2Head
        out.sampleData(ParsableByteArray(pushed1), pushed1.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        out.sampleMetadata(1_000L, C.BUFFER_FLAG_KEY_FRAME, size = frame1.size, offset = frame2Head.size, cryptoData = null)

        // Now push remaining tail of Frame 2 and emit with offset = 0
        out.sampleData(ParsableByteArray(frame2Tail), frame2Tail.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        out.sampleMetadata(2_000L, 0, size = frame2Head.size + frame2Tail.size, offset = 0, cryptoData = null)

        assertEquals(2, emitted.size)
        assertArrayEquals(frame1, emitted[0])
        assertArrayEquals(frame2Head + frame2Tail, emitted[1])

        // Partial garbage before seek must be dropped by resetOnSeek()
        val stale = byteArrayOf(0x7F, 0x7E, 0x7D)
        out.sampleData(ParsableByteArray(stale), stale.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        out.resetOnSeek()
        out.sampleData(ParsableByteArray(frame1), frame1.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        out.sampleMetadata(5_000L, C.BUFFER_FLAG_KEY_FRAME, size = frame1.size, offset = 0, cryptoData = null)
        assertEquals(3, emitted.size)
        assertArrayEquals(frame1, emitted[2])
    }

    @Test
    fun `resolveDv7TransformMode degrades to STRIP_TO_HDR10 when libdovi is unavailable`() {
        val dv81Only = DisplayHdrCapabilities(supportsDolbyVisionDisplay = true, supportedDvProfiles = setOf(8))
        val dv7Capable = DisplayHdrCapabilities(supportsDolbyVisionDisplay = true, supportedDvProfiles = setOf(7, 8))
        val sdrOnly = DisplayHdrCapabilities(supportsHdr10 = true, supportsDolbyVisionDisplay = false)

        assertEquals(Dv7TransformMode.CONVERT_TO_DV81, Media3PlayerEngine.resolveDv7TransformMode(dv81Only, doviAvailable = true))
        assertEquals(Dv7TransformMode.STRIP_TO_HDR10, Media3PlayerEngine.resolveDv7TransformMode(dv81Only, doviAvailable = false))
        assertEquals(Dv7TransformMode.NONE, Media3PlayerEngine.resolveDv7TransformMode(dv7Capable, doviAvailable = false))
        assertEquals(Dv7TransformMode.STRIP_TO_HDR10, Media3PlayerEngine.resolveDv7TransformMode(sdrOnly, doviAvailable = true))
    }

    // ==================== P0 #5: MPV EOF Replay State Machine ====================

    @Test
    fun `MpvEngineActor clears ENDED and eof when replaying after natural EOF`() = runBlocking {
        lateinit var eventSink: NativeMpvEventSink
        lateinit var fakeMpv: NativeMpv
        fakeMpv = object : NativeMpv {
            override fun requestLogMessages(minLevel: String): Int = 0
            override fun setOptionString(name: String, value: String) = Unit
            override fun init() = Unit
            override fun attachBridges(sink: NativeMpvEventSink) { eventSink = sink }
            override fun deactivateBridges() = Unit
            override fun observeProperty(name: String, format: Int) = Unit
            override fun attachSurface(surface: Any) = Unit
            override fun detachSurface() = Unit
            override fun command(args: Array<String>) {
                if (args.firstOrNull() == "loadfile") {
                    eventSink.onNativeEvent(fakeMpv, dev.jdtech.mpv.MPVLib.MpvEvent.MPV_EVENT_START_FILE)
                    eventSink.onNativeEvent(fakeMpv, dev.jdtech.mpv.MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
                    eventSink.onNativeProperty(fakeMpv, "pause", false)
                }
            }
            override fun setPropertyString(name: String, value: String) = Unit
            override fun setPropertyBoolean(name: String, value: Boolean) {
                if (name == "pause" && !value) {
                    eventSink.onNativeProperty(fakeMpv, "eof-reached", false)
                    eventSink.onNativeProperty(fakeMpv, "pause", false)
                }
            }
            override fun setPropertyInt(name: String, value: Int) = Unit
            override fun setPropertyDouble(name: String, value: Double) = Unit
            override fun getPropertyString(name: String): String? = null
            override fun getPropertyInt(name: String): Int? = null
            override fun getPropertyDouble(name: String): Double? = null
            override fun getPropertyBoolean(name: String): Boolean? = null
            override fun destroy() = Unit
        }
        val engine = MpvPlayerEngine(
            platformInfo = object : PlatformInfo { override val supportsHdr: Boolean = false },
            nativeFactory = NativeMpvFactory { fakeMpv },
        )
        try {
            engine.init(PlayerConfig())
            engine.load("file:///dummy.mkv")
            withTimeout(3000) { engine.state.first { it.status == PlaybackStatus.PLAYING } }

            // Natural EOF under keep-open=yes
            eventSink.onNativeProperty(fakeMpv, "eof-reached", true)
            withTimeout(3000) { engine.state.first { it.status == PlaybackStatus.ENDED && it.eof } }

            // User presses Play -> must restore PLAYING & eof=false
            engine.play()
            val replayed = withTimeout(3000) { engine.state.first { it.status == PlaybackStatus.PLAYING && !it.eof } }
            assertFalse(replayed.paused)
            assertFalse(replayed.eof)
        } finally {
            engine.releaseAndAwait()
        }
    }

    // ==================== P0 #6 & #9: StreamingPgsRenderer ====================

    @Test
    fun `embedded PGS single-segment NORMAL PCS waits for PDS and 0x80 END without dropping updates`() {
        val pgs = StreamingPgsRenderer()
        // Helper to build raw [type(1B), len(2B), payload]
        fun seg(type: Int, payload: ByteArray): ByteArray = ByteArray(3 + payload.size).apply {
            this[0] = type.toByte()
            this[1] = ((payload.size ushr 8) and 0xFF).toByte()
            this[2] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, this, 3, payload.size)
        }
        fun pcs(compState: Int, palId: Int, objId: Int): ByteArray = ByteArray(11 + 8).apply {
            this[0] = 0x07; this[1] = 0x80.toByte() // 1920
            this[2] = 0x04; this[3] = 0x38.toByte() // 1080
            this[7] = compState.toByte()
            this[9] = palId.toByte()
            this[10] = 1
            this[11] = ((objId ushr 8) and 0xFF).toByte(); this[12] = (objId and 0xFF).toByte()
            this[13] = 0 // winId
            this[14] = 0 // uncropped
        }
        fun pds(palId: Int, idx: Int, y: Int, cr: Int, cb: Int, alpha: Int): ByteArray =
            byteArrayOf(palId.toByte(), 0, idx.toByte(), y.toByte(), cr.toByte(), cb.toByte(), alpha.toByte())
        fun ods1x1(objId: Int, colorIdx: Int): ByteArray = byteArrayOf(
            ((objId ushr 8) and 0xFF).toByte(), (objId and 0xFF).toByte(),
            0, 0xC0.toByte(), // version=0, first|last
            0, 0, 6,          // dataLen24 = 4 + 2 bytes RLE
            0, 1, 0, 1,       // 1x1
            colorIdx.toByte(), 0, 0, // pixel + EOL
        )

        // Display Set 1 (Epoch Start at 1000ms): object 1 with palette entry 1 alpha=255
        pgs.pushEmbeddedSample(1000L, seg(0x16, pcs(0x80, 0, 1)))
        pgs.pushEmbeddedSample(1000L, seg(0x14, pds(0, 1, 235, 128, 128, 255)))
        pgs.pushEmbeddedSample(1000L, seg(0x15, ods1x1(1, 1)))
        pgs.pushEmbeddedSample(1000L, seg(0x80, ByteArray(0)))

        // Display Set 2 (NORMAL fade at 2000ms): reuses object 1, updates palette entry 1 to alpha=64 BEFORE 0x80 END
        pgs.pushEmbeddedSample(2000L, seg(0x16, pcs(0x00, 0, 1)))
        pgs.pushEmbeddedSample(2000L, seg(0x14, pds(0, 1, 235, 128, 128, 64)))
        pgs.pushEmbeddedSample(2000L, seg(0x80, ByteArray(0)))

        // Push 50 fade display sets (exceeding old MAX_DISPLAY_SET_CACHE = 32)
        for (i in 1..50) {
            val t = 2000L + i * 42L
            pgs.pushEmbeddedSample(t, seg(0x16, pcs(0x00, 0, 1)))
            pgs.pushEmbeddedSample(t, seg(0x14, pds(0, 1, 235, 128, 128, (64 + i).coerceAtMost(255))))
            pgs.pushEmbeddedSample(t, seg(0x80, ByteArray(0)))
        }

        // Verify Display Set 2 did NOT commit prematurely on PCS with stale alpha=255, and wasn't evicted
        val dsField = StreamingPgsRenderer::class.java.getDeclaredField("displaySets").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val map = dsField.get(pgs) as java.util.TreeMap<Long, Any>
        assertTrue("Expected >= 50 cached display sets (old limit was 32)", map.size >= 50)
        val ds2 = map[2000L]
        assertNotNull("Display Set at 2000ms should be present and not evicted", ds2)
        val palField = ds2!!.javaClass.getDeclaredField("paletteYCrCbA").apply { isAccessible = true }
        val pal = palField.get(ds2) as IntArray
        assertEquals("Updated PDS alpha=64 must be captured before 0x80 END", 64, pal[1] and 0xFF)
        pgs.close()
    }

    @Test
    fun `external sup binary search finds segments past a max-size 65535-byte ODS and stops on corrupt garbage`() {
        fun pgHeader(ptsMs: Long, segType: Int, segLen: Int): ByteArray {
            val pts90k = (ptsMs * 90L)
            return ByteArray(13).apply {
                this[0] = 0x50; this[1] = 0x47 // 'PG'
                this[2] = ((pts90k ushr 24) and 0xFF).toByte()
                this[3] = ((pts90k ushr 16) and 0xFF).toByte()
                this[4] = ((pts90k ushr 8) and 0xFF).toByte()
                this[5] = (pts90k and 0xFF).toByte()
                this[10] = segType.toByte()
                this[11] = ((segLen ushr 8) and 0xFF).toByte()
                this[12] = (segLen and 0xFF).toByte()
            }
        }
        val supStream = ByteArrayOutputStream()
        // Segment 0 at 1000ms: PCS Epoch Start
        val pcsPayload = ByteArray(11).apply { this[0] = 7; this[1] = 0x80.toByte(); this[2] = 4; this[3] = 0x38; this[7] = 0x80.toByte() }
        supStream.write(pgHeader(1_000L, 0x16, pcsPayload.size)); supStream.write(pcsPayload)
        // Segment 1 at 1000ms: max-size 65535-byte ODS (65548 B total, > old 65536 scan limit!)
        supStream.write(pgHeader(1_000L, 0x15, 65535)); supStream.write(ByteArray(65535))
        supStream.write(pgHeader(1_000L, 0x80, 0))
        // Add more segments well into upper half up to 60_000ms
        val targetOffset = supStream.size().toLong()
        supStream.write(pgHeader(60_000L, 0x16, pcsPayload.size)); supStream.write(pcsPayload)
        supStream.write(pgHeader(60_000L, 0x80, 0))
        // Pad with a couple more late segments so total > 260 KiB
        repeat(4) { i ->
            val t = 70_000L + i * 10_000L
            supStream.write(pgHeader(t, 0x16, pcsPayload.size)); supStream.write(pcsPayload)
            supStream.write(pgHeader(t, 0x15, 60000)); supStream.write(ByteArray(60000))
            supStream.write(pgHeader(t, 0x80, 0))
        }
        val supBytes = supStream.toByteArray()
        val memSrc = ByteArrayMediaSource(supBytes)
        val pgs = StreamingPgsRenderer()
        val foundOff = pgs.binarySearchSupOffsetLocked(memSrc, 60_000L)
        assertEquals("Binary search must not discard upper half across 65548-byte ODS", targetOffset, foundOff)
        pgs.close()

        // Corrupt 2 MiB garbage .sup must abort resync after <= 256 KiB read
        val bytesReadCounter = AtomicInteger(0)
        val corruptSrc = object : MediaByteSource {
            override val length: Long = 2L * 1024L * 1024L
            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
                val n = minOf(count.toLong(), (length - offset).coerceAtLeast(0L)).toInt()
                if (n <= 0) return -1
                bytesReadCounter.addAndGet(n)
                java.util.Arrays.fill(buffer, dstOffset, dstOffset + n, 0x33.toByte())
                return n
            }
            override fun close() = Unit
        }
        val corruptPgs = StreamingPgsRenderer()
        corruptPgs.attachExternalSup(corruptSrc)
        corruptPgs.prefetchExternalTo(10_000L)
        assertTrue("Corrupt .sup resync must stay bounded (read=${bytesReadCounter.get()})", bytesReadCounter.get() <= 512 * 1024)
        corruptPgs.close()
    }

    // ==================== P0 #8a: Multi-Language VobSub .idx + Sub-Stream Filter ====================

    @Test
    fun `VobsubSubtitleRenderer parses multi-language idx per track and filters DVD sub-stream ID`() {
        val multiIdx = """
            size: 720x480
            palette: 000000, ffffff, 808080, 101010, 202020, 303030, 404040, 505050, 606060, 707070, 808080, 909090, a0a0a0, b0b0b0, c0c0c0, d0d0d0
            id: zh, index: 0
            delay: 00:00:01:000
            timestamp: 00:00:05:000, filepos: 000000000
            timestamp: 00:00:10:000, filepos: 000001000
            id: en, index: 1
            timestamp: 00:00:02:000, filepos: 000000800
            timestamp: 00:00:08:000, filepos: 000001800
        """.trimIndent()

        val hdr0 = VobsubSubtitleRenderer.parseIdx(multiIdx)
        assertEquals(0, hdr0.trackIndex)
        assertEquals("zh", hdr0.trackLang)
        assertEquals(2, hdr0.tracks.size)
        assertEquals(2, hdr0.cues.size)
        assertEquals(6_000L, hdr0.cues[0].ptsMs) // 5000 + 1000 delay
        assertEquals(11_000L, hdr0.cues[1].ptsMs)

        val hdr1 = VobsubSubtitleRenderer.parseIdx(multiIdx, requestedTrackIndex = 1)
        assertEquals(1, hdr1.trackIndex)
        assertEquals("en", hdr1.trackLang)
        assertEquals(0L, hdr1.delayMs) // per-track delay reset!
        assertEquals(2_000L, hdr1.cues[0].ptsMs)

        // Interleaved 0xBD MPEG-PS packets: subStream 0x21 (track 1) followed by 0x20 (track 0)
        fun pesPacket(subStreamId: Int, payload: ByteArray): ByteArray {
            val pesLen = 3 + 1 + payload.size // 3-byte PES header (flags+hdrDataLen=0) + subStreamId + payload
            return ByteArray(6 + pesLen).apply {
                this[0] = 0; this[1] = 0; this[2] = 1; this[3] = 0xBD.toByte()
                this[4] = ((pesLen ushr 8) and 0xFF).toByte()
                this[5] = (pesLen and 0xFF).toByte()
                this[6] = 0x80.toByte(); this[7] = 0; this[8] = 0
                this[9] = subStreamId.toByte()
                System.arraycopy(payload, 0, this, 10, payload.size)
            }
        }
        val spuTrack1 = byteArrayOf(0x00, 0x06, 0x00, 0x04, 0xAA.toByte(), 0xBB.toByte())
        val spuTrack0 = byteArrayOf(0x00, 0x06, 0x00, 0x04, 0x11, 0x22)
        val combined = pesPacket(0x21, spuTrack1) + pesPacket(0x20, spuTrack0)
        val renderer = VobsubSubtitleRenderer()
        assertArrayEquals(spuTrack0, renderer.extractSpuFromMpegPs(combined, combined.size, expectedSubStreamId = 0x20))
        assertArrayEquals(spuTrack1, renderer.extractSpuFromMpegPs(combined, combined.size, expectedSubStreamId = 0x21))
        renderer.close()
    }

    // ==================== P1 #1, #3, #4: Prefetch, SMB Error Classification, Loopback Abort ====================

    @Test
    fun `PrefetchingMediaByteSource utilizes full allocated window and SMB error classifier protects video socket`() {
        assertEquals(512 * 1024, PrefetchingMediaByteSource.CONSTRAINED_WINDOW_BYTES)
        assertEquals(1024 * 1024, PrefetchingMediaByteSource.DEFAULT_WINDOW_BYTES)

        val backing = ByteArray(1024 * 1024) { (it and 0xFF).toByte() }
        val readCalls = AtomicInteger(0)
        val raw = object : MediaByteSource {
            override val length: Long = backing.size.toLong()
            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
                readCalls.incrementAndGet()
                val n = minOf(count, (backing.size - offset.toInt()).coerceAtLeast(0))
                if (n <= 0) return -1
                System.arraycopy(backing, offset.toInt(), buffer, dstOffset, n)
                return n
            }
            override fun close() = Unit
        }
        val prefetched = PrefetchingMediaByteSource(raw, windowBytes = PrefetchingMediaByteSource.CONSTRAINED_WINDOW_BYTES)
        val out = ByteArray(16)
        assertEquals(16, prefetched.readAt(0L, out))
        val callsAfterFirstFill = readCalls.get()
        // Reading near end of 512 KiB window must be a pure in-memory cache hit!
        assertEquals(16, prefetched.readAt((512 * 1024 - 16).toLong(), out))
        assertEquals("Full 512 KiB window must be populated on first refill", callsAfterFirstFill, readCalls.get())
        prefetched.close()

        assertFalse(SmbPlaybackSession.isConnectionResettableError(IOException("STATUS_OBJECT_NAME_NOT_FOUND (0xc0000034)")))
        assertFalse(SmbPlaybackSession.isConnectionResettableError(IOException("STATUS_ACCESS_DENIED")))
        assertTrue(SmbPlaybackSession.isConnectionResettableError(SocketException("Connection reset")))
    }

    @Test
    fun `LoopbackRangeBridge aborts active upstream sources on close and blocks post-close m3u creation`() {
        val bridge = LoopbackRangeBridge()
        val enteredRead = CountDownLatch(1)
        val aborted = AtomicBoolean(false)
        val abortLatch = CountDownLatch(1)

        val url = bridge.registerEntry("slow.mkv") {
            object : MediaByteSource {
                override val length: Long = 1024L * 1024L
                override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
                    enteredRead.countDown()
                    abortLatch.await(5, TimeUnit.SECONDS)
                    throw IOException("aborted")
                }
                override fun abort() {
                    aborted.set(true)
                    abortLatch.countDown()
                }
                override fun close() = Unit
            }
        }

        val clientThread = Thread {
            runCatching {
                URL(url).openConnection().getInputStream().read()
            }
        }.apply { isDaemon = true; start() }

        assertTrue("Worker should enter slow upstream readAt", enteredRead.await(3, TimeUnit.SECONDS))
        bridge.close()
        assertTrue("Bridge close() must call abort() on active upstream MediaByteSource", aborted.get())
        clientThread.join(1000)

        val tmpDir = Files.createTempDirectory("uvu_m3u_test").toFile()
        try {
            try {
                bridge.writeOrderedChaptersPlaylist(tmpDir, listOf("slow.mkv"))
                fail("Expected IllegalStateException writing playlist after close")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals("No leaked .m3u files after closed bridge", 0, tmpDir.listFiles().orEmpty().size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // ==================== P1 #9, #10, #11, #15, #16, P2 #3 ====================

    @Test
    fun `DelayAudioProcessor activates from 0ms startup and applies mid-playback positive and negative shifts`() {
        val proc = DelayAudioProcessor()
        val fmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT) // 4 bytes/frame -> 192 bytes/ms
        proc.configure(fmt)
        proc.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertTrue("Processor must stay active at 0ms so mid-playback delay takes effect", proc.isActive())

        val input1 = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder()) // 10ms
        repeat(1920) { input1.put(0x2A) }
        input1.flip()
        proc.queueInput(input1)
        val out1 = proc.output
        assertEquals(1920, out1.remaining())
        assertEquals(0x2A.toByte(), out1.get(0))

        // Mid-playback +5ms delay (960 bytes silence prepended) without flush
        proc.setDelayMs(5L)
        val input2 = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        repeat(1920) { input2.put(0x3B) }
        input2.flip()
        proc.queueInput(input2)
        val out2 = proc.output
        assertEquals(960 + 1920, out2.remaining())
        assertEquals(0.toByte(), out2.get(0))
        assertEquals(0x3B.toByte(), out2.get(960))

        // Mid-playback back to 0ms (-5ms delta -> drop 960 bytes)
        proc.setDelayMs(0L)
        val input3 = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        repeat(1920) { input3.put(0x4C) }
        input3.flip()
        proc.queueInput(input3)
        val out3 = proc.output
        assertEquals(960, out3.remaining())
    }

    @Test
    fun `MpvConfigSpec hwdec, TV refresh-rate mode selection, diag privacy, filename extraction and loopback redaction`() {
        assertEquals("no", MpvConfigSpec.resolveEffectiveHwdec("mediacodec", MpvLaunchProfile.DV5_TONEMAP))
        assertEquals("mediacodec-copy", MpvConfigSpec.resolveEffectiveHwdec("mediacodec-copy", MpvLaunchProfile.COMPAT_SW))
        assertEquals("mediacodec", MpvConfigSpec.resolveEffectiveHwdec("mediacodec", MpvLaunchProfile.COMPAT_SW))
        assertEquals("no", MpvConfigSpec.resolveEffectiveHwdec("no", MpvLaunchProfile.COMPAT_SW))
        // P1 regression: MPV must always initialize with sub-auto=no so sibling subtitle toggle is never bypassed
        val initOpts = MpvConfigSpec.initOptions(
            config = io.github.beingnoability.uvuplayer.core.player.PlayerConfig(),
            profile = MpvLaunchProfile.COMPAT_SW,
            isConstrainedMemory = false,
        )
        assertEquals("no", initOpts.find { it.first == "sub-auto" }?.second)

        val modes = listOf(
            1 to Triple(3840, 2160, 60.0f),
            2 to Triple(3840, 2160, 23.976f),
            3 to Triple(3840, 2160, 50.0f),
            4 to Triple(1920, 1080, 23.976f),
        )
        assertEquals(2, selectBestDisplayModeForFps(23.976, 3840, 2160, modes))
        assertEquals(3, selectBestDisplayModeForFps(25.0, 3840, 2160, modes)) // 2x multiplier = 50Hz

        // P1 #10 privacy: extensionless titles with dots must NEVER leak title text
        assertEquals("unknown", EpisodeLoader.resolveDiagContainerLabel(ProbedContainerKind.UNKNOWN, "Dr. Stone - Ep 01"))
        assertEquals("unknown", EpisodeLoader.resolveDiagContainerLabel(ProbedContainerKind.UNKNOWN, "Re.Zero - 05"))
        assertEquals("mkv", EpisodeLoader.resolveDiagContainerLabel(ProbedContainerKind.UNKNOWN, "Episode 01.mkv"))
        assertEquals("matroska", EpisodeLoader.resolveDiagContainerLabel(ProbedContainerKind.MATROSKA, "Dr. Stone - Ep 01"))

        // P1 #16 real filename extraction for remote ordered-chapters using real SmbPlaybackLocator & MediaKeys formats
        val smbLocatorItem = PlayableMedia(
            url = SmbPlaybackLocator("conn-1", "Anime/Season 1/NCOP_01.mkv").toUrl(),
            title = "第一话",
            sourceKind = MediaSourceKind.SMB,
            mediaKey = MediaKeys.smb("conn-1", "Anime/Season 1/NCOP_01.mkv"),
        )
        assertEquals("NCOP_01.mkv", EpisodeLoader.extractRealMediaFileName(smbLocatorItem))

        val smbKeyOnlyItem = PlayableMedia(
            url = "smbfd://invalid",
            title = "第二话",
            sourceKind = MediaSourceKind.SMB,
            mediaKey = MediaKeys.smb("conn-1", "Anime/Season 1/Ep02.mkv"),
        )
        assertEquals("Ep02.mkv", EpisodeLoader.extractRealMediaFileName(smbKeyOnlyItem))

        val webDavItem = PlayableMedia(
            url = "https://example.invalid/dav/stream?id=42",
            title = "片尾曲",
            sourceKind = MediaSourceKind.WEBDAV,
            mediaKey = MediaKeys.webDav("wd-1", "/Anime/NCED_01.mkv"),
        )
        assertEquals("NCED_01.mkv", EpisodeLoader.extractRealMediaFileName(webDavItem))

        // P2 #3 loopback URL token redaction
        assertEquals(
            "Opening http://127.0.0.1:43210/<redacted-token>/main_1.mkv",
            redactSensitiveText("Opening http://127.0.0.1:43210/deadbeef0123456789abcdef01234567/main_1.mkv"),
        )
    }

    @Test
    fun `MediaContainerProbe skips MKV cover-art video track and guards against MP4 64-bit boxSize overflow`() {
        // Corrupt MP4 with ftyp followed by boxSize=1 largesize=Long.MAX_VALUE must terminate cleanly without overflow
        val corruptMp4 = ByteArrayOutputStream().apply {
            // ftyp (16 bytes)
            write(byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()))
            write("isom\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII))
            // corrupt box with size=1, largesize=0x7FFF_FFFF_FFFF_FFFF
            write(byteArrayOf(0, 0, 0, 1, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte()))
            write(byteArrayOf(0x7F, -1, -1, -1, -1, -1, -1, -1))
        }.toByteArray()
        val mp4Res = MediaContainerProbe.probe(ByteArrayMediaSource(corruptMp4), "corrupt.mp4")
        assertEquals(ProbedContainerKind.MP4, mp4Res.containerKind)
        assertNull(mp4Res.videoCodec)

        // MKV with Track 1 = V_MJPEG cover art, Track 2 = V_MPEG4/ISO/AVC Hi10P (avcC version=1, profile=110)
        fun ebmlElem(idBytes: ByteArray, payload: ByteArray): ByteArray {
            val sz = payload.size
            val szBytes = if (sz < 127) {
                byteArrayOf((0x80 or sz).toByte())
            } else {
                byteArrayOf((0x40 or (sz ushr 8)).toByte(), (sz and 0xFF).toByte())
            }
            return idBytes + szBytes + payload
        }
        val coverTrack = ebmlElem(
            byteArrayOf(0xAE.toByte()),
            ebmlElem(byteArrayOf(0x83.toByte()), byteArrayOf(1)) +
                ebmlElem(byteArrayOf(0x86.toByte()), "V_MJPEG".toByteArray(Charsets.US_ASCII)),
        )
        val mainTrack = ebmlElem(
            byteArrayOf(0xAE.toByte()),
            ebmlElem(byteArrayOf(0x83.toByte()), byteArrayOf(1)) +
                ebmlElem(byteArrayOf(0x86.toByte()), "V_MPEG4/ISO/AVC".toByteArray(Charsets.US_ASCII)) +
                ebmlElem(byteArrayOf(0x63, 0xA2.toByte()), byteArrayOf(1, 110, 0, 41)),
        )
        val tracks = ebmlElem(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), coverTrack + mainTrack)
        val seg = ebmlElem(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67), tracks)
        val mkv = ebmlElem(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), ByteArray(0)) + seg

        val mkvRes = MediaContainerProbe.probe(ByteArrayMediaSource(mkv), "cover_hi10p.mkv")
        assertEquals(ProbedContainerKind.MATROSKA, mkvRes.containerKind)
        assertEquals("V_MPEG4/ISO/AVC", mkvRes.videoCodec)
        assertTrue("Must skip V_MJPEG cover track and detect Hi10P on main track", mkvRes.isHi10P)
    }

    @Test
    fun `MpvPlayerEngine async load advances MpvLoadReadyGate synchronously and releaseAsync is idempotent`() = runBlocking {
        val ioExec = Executors.newSingleThreadExecutor()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        lateinit var eventSink: NativeMpvEventSink
        val loadedUrls = mutableListOf<String>()
        lateinit var fakeMpv: NativeMpv
        fakeMpv = object : NativeMpv {
            override fun requestLogMessages(minLevel: String): Int = 0
            override fun setOptionString(name: String, value: String) = Unit
            override fun init() = Unit
            override fun attachBridges(sink: NativeMpvEventSink) { eventSink = sink }
            override fun deactivateBridges() = Unit
            override fun observeProperty(name: String, format: Int) = Unit
            override fun attachSurface(surface: Any) = Unit
            override fun detachSurface() = Unit
            override fun command(args: Array<String>) {
                if (args.firstOrNull() == "loadfile") {
                    loadedUrls += args.getOrElse(1) { "" }
                    eventSink.onNativeEvent(fakeMpv, dev.jdtech.mpv.MPVLib.MpvEvent.MPV_EVENT_START_FILE)
                    eventSink.onNativeEvent(fakeMpv, dev.jdtech.mpv.MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
                }
            }
            override fun setPropertyString(name: String, value: String) = Unit
            override fun setPropertyBoolean(name: String, value: Boolean) = Unit
            override fun setPropertyInt(name: String, value: Int) = Unit
            override fun setPropertyDouble(name: String, value: Double) = Unit
            override fun getPropertyString(name: String): String? = null
            override fun getPropertyInt(name: String): Int? = null
            override fun getPropertyDouble(name: String): Double? = null
            override fun getPropertyBoolean(name: String): Boolean? = null
            override fun destroy() = Unit
        }

        val engine = MpvPlayerEngine(
            platformInfo = object : PlatformInfo { override val supportsHdr: Boolean = false },
            nativeFactory = NativeMpvFactory { fakeMpv },
            ioDispatcher = ioDispatcher,
        )
        try {
            engine.init(PlayerConfig())
            // Episode 1 completes to READY
            engine.load(PlaybackMediaSource(url = "/ep1.mkv", displayName = "ep1.mkv", sourceKind = MediaSourceKind.LOCAL))
            assertEquals(PlaybackStatus.READY, withTimeout(3000) { engine.awaitCurrentLoadTerminal() })
            assertTrue(withTimeout(3000) { engine.startPlaybackAt(0L, true) })

            // Switch to Episode 2 while ioDispatcher is temporarily stalled
            engine.beginSourceSwitch()
            val ioBlocker = CountDownLatch(1)
            val ioEntered = CountDownLatch(1)
            ioExec.execute {
                ioEntered.countDown()
                ioBlocker.await(5, TimeUnit.SECONDS)
            }
            assertTrue(ioEntered.await(2, TimeUnit.SECONDS))

            engine.load(PlaybackMediaSource(url = "/ep2.mkv", displayName = "ep2.mkv", sourceKind = MediaSourceKind.LOCAL))

            // Immediately after load() returns, awaitCurrentLoadTerminal() and startPlaybackAt() MUST wait on Ep2,
            // never returning Ep1's stale READY or failing startPlaybackAt() with activeLoad == null.
            val ep2Terminal = async { engine.awaitCurrentLoadTerminal() }
            val ep2Start = async { engine.startPlaybackAt(5_000L, true) }
            delay(80)
            assertFalse("awaitCurrentLoadTerminal must not return Ep1 stale READY", ep2Terminal.isCompleted)
            assertFalse("startPlaybackAt must stay queued while Ep2 ioScope resolves", ep2Start.isCompleted)

            ioBlocker.countDown()
            assertEquals(PlaybackStatus.READY, withTimeout(3000) { ep2Terminal.await() })
            assertTrue("Queued startPlaybackAt must succeed once Ep2 loads", withTimeout(3000) { ep2Start.await() })
            assertEquals(listOf("/ep1.mkv", "/ep2.mkv"), loadedUrls)

            // Double releaseAsync() must be idempotent and never hang
            val r1 = engine.releaseAsync()
            val r2 = engine.releaseAsync()
            withTimeout(3000) {
                r1.await()
                r2.await()
            }
        } finally {
            ioExec.shutdownNow()
        }
    }

    private class ByteArrayMediaSource(private val bytes: ByteArray) : MediaByteSource {
        override val length: Long = bytes.size.toLong()
        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
            if (offset >= bytes.size) return -1
            val n = minOf(count, bytes.size - offset.toInt())
            System.arraycopy(bytes, offset.toInt(), buffer, dstOffset, n)
            return n
        }
        override fun close() = Unit
    }
}
