package io.github.beingnoability.uvuplayer.core.subtitle

import android.graphics.Bitmap
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import java.io.ByteArrayOutputStream
import java.util.TreeMap
import java.util.zip.Inflater

/**
 * DVD VobSub（外挂 `.idx` + `.sub` 及内封 MKV `S_VOBSUB` zlib/raw）渲染器：
 * - 解析 `.idx` 文本（`size:`、`palette:` 16 色、`delay:`、`timestamp: ..., filepos: ...`）；
 * - 对外挂 `.sub` 执行 O(log N) 二分索引 + 按 `filepos` 随机读 MPEG-2 PS Pack (`0x000001BA` / `0x000001BD`) 拼装 SPU 包；
 * - 内封 MKV `S_VOBSUB` 自动识别并解压 zlib 压缩 SPU 样本；
 * - 完整解码 DVD 2-bit 隔行 RLE + 控制序列（`0x03` 调色板、`0x04` Alpha、`0x05` 区域、`0x06` 奇偶场偏移、`0x02` 停止延时），
 *   并对 RGB 施加 `hdrDimmer`（绝不压 Alpha）。
 */
internal class VobsubSubtitleRenderer : AutoCloseable {

    internal data class IdxCue(val ptsMs: Long, val filePos: Long)

    internal data class IdxTrack(
        val index: Int,
        val lang: String?,
        val delayMs: Long,
        val cues: List<IdxCue>,
    )

    internal data class IdxHeader(
        val width: Int = 720,
        val height: Int = 576,
        val paletteRgb: IntArray = DEFAULT_PALETTE,
        val delayMs: Long = 0L,
        val cues: List<IdxCue> = emptyList(),
        val trackIndex: Int = 0,
        val trackLang: String? = null,
        val tracks: List<IdxTrack> = emptyList(),
    )

    companion object {
        private val DEFAULT_PALETTE = IntArray(16) { i ->
            when (i) {
                0 -> 0x000000
                1 -> 0xFFFFFF
                2 -> 0x808080
                else -> 0xE0E0E0
            }
        }
        private val SIZE_REGEX = Regex("""size:\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val PALETTE_REGEX = Regex("""palette:\s*(.+)""", RegexOption.IGNORE_CASE)
        private val TRACK_ID_REGEX = Regex("""id:\s*([^,\s]+)\s*,\s*index:\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val DELAY_REGEX = Regex("""delay:\s*([+-]?)(\d+):(\d+):(\d+):(\d+)""", RegexOption.IGNORE_CASE)
        private val CUE_REGEX = Regex(
            """timestamp:\s*([+-]?)(\d+):(\d+):(\d+):(\d+)\s*,\s*filepos:\s*([0-9a-fA-F]+)""",
            RegexOption.IGNORE_CASE,
        )
        private const val MAX_SPU_CACHE = 64
        private const val MAX_SUB_READ_BYTES = 128 * 1024

        fun parseIdx(idxText: String, requestedTrackIndex: Int? = null): IdxHeader {
            var width = 720
            var height = 576
            var palette = DEFAULT_PALETTE.copyOf()
            var currentIndex = 0
            var currentLang: String? = null
            var currentDelayMs = 0L
            var hasSeenTrackHeader = false

            class TrackBucket(val index: Int, var lang: String?, var delayMs: Long = 0L) {
                val cues = ArrayList<IdxCue>()
            }

            val buckets = LinkedHashMap<Int, TrackBucket>()
            fun activeBucket(): TrackBucket =
                buckets.getOrPut(currentIndex) { TrackBucket(currentIndex, currentLang, currentDelayMs) }

            for (rawLine in idxText.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                SIZE_REGEX.find(line)?.let { m ->
                    width = m.groupValues[1].toIntOrNull()?.coerceIn(64, 4096) ?: width
                    height = m.groupValues[2].toIntOrNull()?.coerceIn(64, 4096) ?: height
                    return@let
                }
                PALETTE_REGEX.find(line)?.let { m ->
                    val parts = m.groupValues[1].split(',').map { it.trim() }
                    if (parts.size >= 16) {
                        palette = IntArray(16) { idx ->
                            parts[idx].toIntOrNull(16) ?: DEFAULT_PALETTE[idx]
                        }
                    }
                    return@let
                }
                TRACK_ID_REGEX.find(line)?.let { m ->
                    val lang = m.groupValues[1].trim().takeIf { it.isNotEmpty() }
                    val idx = m.groupValues[2].toIntOrNull() ?: return@let
                    currentIndex = idx
                    currentLang = lang
                    currentDelayMs = 0L
                    hasSeenTrackHeader = true
                    buckets.getOrPut(idx) { TrackBucket(idx, lang, 0L) }.lang = lang
                    return@let
                }
                DELAY_REGEX.find(line)?.let { m ->
                    currentDelayMs = parseSignedIdxTimeMs(m)
                    if (hasSeenTrackHeader) {
                        activeBucket().delayMs = currentDelayMs
                    }
                    return@let
                }
                CUE_REGEX.find(line)?.let { m ->
                    val pts = parseSignedIdxTimeMs(m) + currentDelayMs
                    val pos = m.groupValues[6].toLongOrNull(16) ?: return@let
                    if (pts >= 0L && pos >= 0L) {
                        val b = activeBucket()
                        b.delayMs = currentDelayMs
                        b.cues += IdxCue(ptsMs = pts, filePos = pos)
                    }
                }
            }
            val parsedTracks = buckets.values.map { b ->
                b.cues.sortBy { it.ptsMs }
                IdxTrack(index = b.index, lang = b.lang, delayMs = b.delayMs, cues = b.cues)
            }
            val selected = requestedTrackIndex?.let { req ->
                parsedTracks.firstOrNull { it.index == req && it.cues.isNotEmpty() }
            } ?: parsedTracks.firstOrNull { it.cues.isNotEmpty() }
                ?: parsedTracks.firstOrNull()

            return IdxHeader(
                width = width,
                height = height,
                paletteRgb = palette,
                delayMs = selected?.delayMs ?: currentDelayMs,
                cues = selected?.cues ?: emptyList(),
                trackIndex = selected?.index ?: 0,
                trackLang = selected?.lang,
                tracks = parsedTracks,
            )
        }

        private fun parseSignedIdxTimeMs(m: MatchResult): Long {
            val sign = if (m.groupValues[1] == "-") -1L else 1L
            val h = m.groupValues[2].toLongOrNull() ?: 0L
            val min = m.groupValues[3].toLongOrNull() ?: 0L
            val s = m.groupValues[4].toLongOrNull() ?: 0L
            val ms = m.groupValues[5].toLongOrNull() ?: 0L
            return sign * (((h * 3600L + min * 60L + s) * 1000L) + ms)
        }

        /** 解析原始 DVD SPU 包为 [DecodedSpu]（纯 Kotlin 可 JVM 单测）。 */
        internal fun decodeSpuPacket(
            spu: ByteArray,
            ptsMs: Long,
            canvasW: Int,
            canvasH: Int,
        ): DecodedSpu? {
            if (spu.size < 4) return null
            val packetSize = u16be(spu, 0).coerceAtMost(spu.size)
            val ctrlStart = u16be(spu, 2)
            if (ctrlStart < 4 || ctrlStart >= packetSize) return null

            val colorIdx = IntArray(4) { it }
            val alphaNibbles = IntArray(4) { if (it == 0) 0 else 15 }
            var x1 = 0
            var x2 = 0
            var y1 = 0
            var y2 = 0
            var evenOff = 0
            var oddOff = 0
            var durationMs = 4_000L

            var ctrlPos = ctrlStart
            var safety = 0
            while (ctrlPos + 4 <= packetSize && safety++ < 32) {
                val dateTicks = u16be(spu, ctrlPos) // 1024/90000s (~11.377ms)
                val nextCtrl = u16be(spu, ctrlPos + 2)
                var cmdPos = ctrlPos + 4
                while (cmdPos < packetSize) {
                    val cmd = spu[cmdPos++].toInt() and 0xFF
                    when (cmd) {
                        0x00, 0x01 -> Unit // force / start display
                        0x02 -> {
                            val stopMs = (dateTicks.toLong() * 1024L * 1000L) / 90_000L
                            if (stopMs > 0L) durationMs = stopMs
                        }
                        0x03 -> {
                            if (cmdPos + 2 > packetSize) break
                            val b0 = spu[cmdPos++].toInt() and 0xFF
                            val b1 = spu[cmdPos++].toInt() and 0xFF
                            colorIdx[3] = (b0 ushr 4) and 0x0F
                            colorIdx[2] = b0 and 0x0F
                            colorIdx[1] = (b1 ushr 4) and 0x0F
                            colorIdx[0] = b1 and 0x0F
                        }
                        0x04 -> {
                            if (cmdPos + 2 > packetSize) break
                            val b0 = spu[cmdPos++].toInt() and 0xFF
                            val b1 = spu[cmdPos++].toInt() and 0xFF
                            alphaNibbles[3] = (b0 ushr 4) and 0x0F
                            alphaNibbles[2] = b0 and 0x0F
                            alphaNibbles[1] = (b1 ushr 4) and 0x0F
                            alphaNibbles[0] = b1 and 0x0F
                        }
                        0x05 -> {
                            if (cmdPos + 6 > packetSize) break
                            val b0 = spu[cmdPos++].toInt() and 0xFF
                            val b1 = spu[cmdPos++].toInt() and 0xFF
                            val b2 = spu[cmdPos++].toInt() and 0xFF
                            val b3 = spu[cmdPos++].toInt() and 0xFF
                            val b4 = spu[cmdPos++].toInt() and 0xFF
                            val b5 = spu[cmdPos++].toInt() and 0xFF
                            x1 = (b0 shl 4) or (b1 ushr 4)
                            x2 = ((b1 and 0x0F) shl 8) or b2
                            y1 = (b3 shl 4) or (b4 ushr 4)
                            y2 = ((b4 and 0x0F) shl 8) or b5
                        }
                        0x06 -> {
                            if (cmdPos + 4 > packetSize) break
                            evenOff = u16be(spu, cmdPos)
                            oddOff = u16be(spu, cmdPos + 2)
                            cmdPos += 4
                        }
                        0xFF -> break
                        else -> break
                    }
                }
                if (nextCtrl <= ctrlPos || nextCtrl >= packetSize) break
                ctrlPos = nextCtrl
            }

            val w = (x2 - x1 + 1).coerceIn(0, canvasW)
            val h = (y2 - y1 + 1).coerceIn(0, canvasH)
            if (w <= 0 || h <= 0 || evenOff <= 0 || evenOff >= ctrlStart) return null

            val pixels2Bit = ByteArray(w * h)
            decodeFieldRle(spu, evenOff, ctrlStart, pixels2Bit, w, h, startRow = 0)
            if (oddOff > 0 && oddOff < ctrlStart) {
                decodeFieldRle(spu, oddOff, ctrlStart, pixels2Bit, w, h, startRow = 1)
            }
            return DecodedSpu(
                ptsMs = ptsMs,
                endMs = ptsMs + durationMs.coerceIn(200L, 15_000L),
                x = x1,
                y = y1,
                w = w,
                h = h,
                colorIdx = colorIdx,
                alphaNibbles = alphaNibbles,
                pixels2Bit = pixels2Bit,
            )
        }

        private fun decodeFieldRle(
            spu: ByteArray,
            startOffset: Int,
            limit: Int,
            out: ByteArray,
            w: Int,
            h: Int,
            startRow: Int,
        ) {
            var nibblePos = startOffset * 2
            val nibbleEnd = limit * 2
            var y = startRow

            fun nextNibble(): Int {
                if (nibblePos >= nibbleEnd) return -1
                val byteVal = spu[nibblePos ushr 1].toInt() and 0xFF
                val v = if ((nibblePos and 1) == 0) (byteVal ushr 4) else (byteVal and 0x0F)
                nibblePos++
                return v
            }

            while (y < h && nibblePos < nibbleEnd) {
                var x = 0
                while (x < w && nibblePos < nibbleEnd) {
                    var code = nextNibble()
                    if (code < 0) break
                    if (code < 4) {
                        val n2 = nextNibble()
                        if (n2 < 0) break
                        code = (code shl 4) or n2
                        if (code < 16) {
                            val n3 = nextNibble()
                            if (n3 < 0) break
                            code = (code shl 4) or n3
                            if (code < 64) {
                                val n4 = nextNibble()
                                if (n4 < 0) break
                                code = (code shl 4) or n4
                            }
                        }
                    }
                    val color = code and 0x03
                    var count = code ushr 2
                    if (count == 0) count = w - x // fill remainder of line
                    val endX = (x + count).coerceAtMost(w)
                    val rowBase = y * w
                    if (color != 0) {
                        for (i in x until endX) out[rowBase + i] = color.toByte()
                    }
                    x = endX
                }
                // Byte-align at end of each line
                if ((nibblePos and 1) != 0) nibblePos++
                y += 2
            }
        }

        private fun u16be(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
    }

    internal data class DecodedSpu(
        val ptsMs: Long,
        val endMs: Long,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val colorIdx: IntArray,
        val alphaNibbles: IntArray,
        val pixels2Bit: ByteArray,
    )

    private val stateLock = Any()
    private val ioLock = Any()
    @Volatile private var header: IdxHeader = IdxHeader()
    @Volatile private var subSource: MediaByteSource? = null
    private val embeddedCache = TreeMap<Long, DecodedSpu>()

    private var lastCuePts: Long = Long.MIN_VALUE
    private var lastDimmer: Float = Float.NaN
    private var cachedFrame: BitmapSubtitleFrame? = null

    val hasExternalSource: Boolean
        get() = subSource != null

    fun needsExternalPrefetch(timeMs: Long): Boolean {
        if (subSource == null) return false
        val cues = header.cues
        val best = findCueIndex(cues, timeMs)
        if (best < 0) return false
        val targetPts = cues[best].ptsMs
        return synchronized(stateLock) { !embeddedCache.containsKey(targetPts) }
    }

    /** 后台线程加载 `timeMs` 对应外挂 `.sub` SPU（顺带预取下一条），严禁阻塞主线程。 */
    fun prefetchExternalAt(timeMs: Long): Boolean {
        synchronized(ioLock) {
            val src = subSource ?: return false
            val hdr = header
            val cues = hdr.cues
            val best = findCueIndex(cues, timeMs)
            if (best < 0) return false
            var loadedAny = false
            for (idx in best..minOf(best + 1, cues.size - 1)) {
                if (subSource !== src) break
                val cue = cues[idx]
                val alreadyCached = synchronized(stateLock) { embeddedCache.containsKey(cue.ptsMs) }
                if (alreadyCached) continue
                val decoded = readExternalCueOnIoLocked(src, hdr, cues, idx) ?: continue
                synchronized(stateLock) {
                    if (subSource === src) {
                        embeddedCache[cue.ptsMs] = decoded
                        while (embeddedCache.size > MAX_SPU_CACHE) {
                            embeddedCache.pollFirstEntry()
                        }
                        loadedAny = true
                    }
                }
            }
            return loadedAny
        }
    }

    fun openExternal(
        idxText: String,
        subByteSource: MediaByteSource,
        requestedTrackIndex: Int? = null,
    ) {
        synchronized(ioLock) {
            runCatching { subSource?.close() }
            synchronized(stateLock) {
                clearInternalLocked()
                header = parseIdx(idxText, requestedTrackIndex = requestedTrackIndex)
            }
            subSource = subByteSource
        }
    }

    fun openEmbedded(codecPrivateIdxText: String) {
        synchronized(stateLock) {
            clearInternalLocked()
            header = parseIdx(codecPrivateIdxText)
        }
    }

    fun pushEmbeddedSample(ptsMs: Long, rawSample: ByteArray, durationMsHint: Long = -1L) {
        synchronized(stateLock) {
            val spuBytes = maybeDecompressZlib(rawSample)
            val decoded = decodeSpuPacket(spuBytes, ptsMs, header.width, header.height) ?: return
            val adjusted = if (durationMsHint > 0L) {
                decoded.copy(endMs = ptsMs + durationMsHint)
            } else {
                decoded
            }
            embeddedCache[ptsMs] = adjusted
            while (embeddedCache.size > MAX_SPU_CACHE) {
                embeddedCache.pollFirstEntry()
            }
        }
    }

    fun seekTo(targetPtsMs: Long) {
        synchronized(stateLock) {
            embeddedCache.clear()
            invalidateFrameCacheLocked()
        }
    }

    fun getFrameAt(timeMs: Long, hdrDimmer: Float, allowExternalIo: Boolean = true): BitmapSubtitleFrame? {
        if (allowExternalIo && needsExternalPrefetch(timeMs)) {
            prefetchExternalAt(timeMs)
        }
        synchronized(stateLock) {
            val spu: DecodedSpu? = if (subSource != null && header.cues.isNotEmpty()) {
                val best = findCueIndex(header.cues, timeMs)
                if (best >= 0) {
                    embeddedCache[header.cues[best].ptsMs]?.takeIf { timeMs <= it.endMs }
                } else {
                    null
                }
            } else {
                embeddedCache.floorEntry(timeMs)?.value?.takeIf { timeMs <= it.endMs }
            }

            if (spu == null) {
                if (cachedFrame != null) {
                    invalidateFrameCacheLocked()
                    return BitmapSubtitleFrame(timeMs, Long.MAX_VALUE, header.width, header.height, emptyList())
                }
                return null
            }

            if (spu.ptsMs == lastCuePts && hdrDimmer == lastDimmer) {
                return cachedFrame
            }
            invalidateFrameCacheLocked()
            val frame = renderSpuToFrameLocked(spu, hdrDimmer)
            lastCuePts = spu.ptsMs
            lastDimmer = hdrDimmer
            cachedFrame = frame
            return frame
        }
    }

    override fun close() {
        val oldSrc = subSource
        subSource = null
        runCatching { oldSrc?.abort() }
        synchronized(stateLock) {
            clearInternalLocked()
        }
        synchronized(ioLock) {
            runCatching { oldSrc?.close() }
        }
    }

    private fun findCueIndex(cues: List<IdxCue>, timeMs: Long): Int {
        var lo = 0
        var hi = cues.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].ptsMs <= timeMs) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun readExternalCueOnIoLocked(
        src: MediaByteSource,
        hdr: IdxHeader,
        cues: List<IdxCue>,
        idx: Int,
    ): DecodedSpu? {
        val cue = cues[idx]
        val nextSameTrackPos = if (idx + 1 < cues.size && cues[idx + 1].filePos > cue.filePos) {
            cues[idx + 1].filePos
        } else {
            src.length
        }
        val readLen = (nextSameTrackPos - cue.filePos).coerceIn(2048L, MAX_SUB_READ_BYTES.toLong()).toInt()
        val buf = ByteArray(readLen)
        val got = readFullyAt(src, cue.filePos, buf, readLen)
        if (got < 16) return null
        val expectedSubStreamId = 0x20 + (hdr.trackIndex and 0x1F)
        val spuPacket = extractSpuFromMpegPs(buf, got, expectedSubStreamId = expectedSubStreamId) ?: return null
        return decodeSpuPacket(spuPacket, cue.ptsMs, hdr.width, hdr.height)
    }

    /** 从 `.sub` MPEG-2 PS Pack (`0x000001BD` Private Stream 1) 提取拼装完整 SPU 包（按 DVD 子流 ID 0x20+index 精确过滤）。 */
    internal fun extractSpuFromMpegPs(
        buf: ByteArray,
        len: Int,
        expectedSubStreamId: Int? = null,
    ): ByteArray? {
        val out = ByteArrayOutputStream(4096)
        var pos = 0
        var expectedSpuSize = -1

        while (pos + 6 <= len) {
            // Find next 0x000001 start code
            if (buf[pos] != 0.toByte() || buf[pos + 1] != 0.toByte() || buf[pos + 2] != 1.toByte()) {
                pos++
                continue
            }
            val streamId = buf[pos + 3].toInt() and 0xFF
            when (streamId) {
                0xBA -> { // Pack header
                    if (pos + 14 > len) break
                    val stuffing = buf[pos + 13].toInt() and 0x07
                    pos += 14 + stuffing
                }
                0xBD -> { // Private Stream 1 (DVD SPU)
                    val pesLen = u16be(buf, pos + 4)
                    val pesEnd = (pos + 6 + pesLen).coerceAtMost(len)
                    if (pos + 9 > pesEnd) break
                    val hdrDataLen = buf[pos + 8].toInt() and 0xFF
                    val subStreamIdPos = pos + 9 + hdrDataLen
                    if (subStreamIdPos < pesEnd) {
                        val subStreamId = buf[subStreamIdPos].toInt() and 0xFF
                        val matchesTrack = expectedSubStreamId == null || subStreamId == expectedSubStreamId
                        val payloadStart = subStreamIdPos + 1
                        if (matchesTrack && payloadStart < pesEnd) {
                            out.write(buf, payloadStart, pesEnd - payloadStart)
                            if (expectedSpuSize < 0 && out.size() >= 2) {
                                val b = out.toByteArray()
                                expectedSpuSize = u16be(b, 0)
                            }
                        }
                    }
                    pos = pesEnd
                    if (expectedSpuSize > 0 && out.size() >= expectedSpuSize) break
                }
                else -> {
                    val pesLen = u16be(buf, pos + 4)
                    val next = pos + 6 + pesLen
                    pos = if (next > pos) next else pos + 4
                }
            }
        }
        val bytes = out.toByteArray()
        return if (bytes.size >= 4) bytes else null
    }

    private fun maybeDecompressZlib(raw: ByteArray): ByteArray {
        if (raw.size >= 2 && (raw[0].toInt() and 0xFF) == 0x78 &&
            ((raw[1].toInt() and 0xFF) in setOf(0x01, 0x5E, 0x9C, 0xDA))
        ) {
            val inflater = Inflater()
            try {
                inflater.setInput(raw)
                val out = ByteArrayOutputStream(raw.size * 3)
                val tmp = ByteArray(4096)
                while (!inflater.finished()) {
                    val n = inflater.inflate(tmp)
                    if (n <= 0) break
                    out.write(tmp, 0, n)
                }
                val res = out.toByteArray()
                if (res.size >= 4) return res
            } catch (_: Throwable) {
                // Not valid zlib — fall back to raw SPU bytes
                return raw
            } finally {
                inflater.end()
            }
        }
        return raw
    }

    private fun renderSpuToFrameLocked(spu: DecodedSpu, hdrDimmer: Float): BitmapSubtitleFrame {
        val dim = hdrDimmer.coerceIn(0.1f, 1.0f)
        val argb4 = IntArray(4) { i ->
            val alpha = (spu.alphaNibbles[i] * 17).coerceIn(0, 255)
            if (alpha == 0) {
                0
            } else {
                val rgb = header.paletteRgb[spu.colorIdx[i].coerceIn(0, 15)]
                val r = (((rgb ushr 16) and 0xFF) * dim).toInt().coerceIn(0, 255)
                val g = (((rgb ushr 8) and 0xFF) * dim).toInt().coerceIn(0, 255)
                val b = ((rgb and 0xFF) * dim).toInt().coerceIn(0, 255)
                (alpha shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val pixels = IntArray(spu.w * spu.h) { idx ->
            argb4[spu.pixels2Bit[idx].toInt() and 0x03]
        }
        val bmp = Bitmap.createBitmap(pixels, spu.w, spu.h, Bitmap.Config.ARGB_8888)
        return BitmapSubtitleFrame(
            ptsMs = spu.ptsMs,
            endMs = spu.endMs,
            canvasWidth = header.width,
            canvasHeight = header.height,
            items = listOf(BitmapSubtitleItem(bitmap = bmp, destX = spu.x, destY = spu.y)),
        )
    }

    private fun clearInternalLocked() {
        embeddedCache.clear()
        invalidateFrameCacheLocked()
    }

    private fun invalidateFrameCacheLocked() {
        cachedFrame = null
        lastCuePts = Long.MIN_VALUE
        lastDimmer = Float.NaN
    }

    private fun readFullyAt(source: MediaByteSource, offset: Long, dst: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = source.readAt(offset + total, dst, total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }
}
