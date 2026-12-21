package io.github.beingnoability.uvuplayer.core.subtitle

import android.graphics.Bitmap
import android.graphics.Rect
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import java.io.ByteArrayOutputStream
import java.util.TreeMap

internal data class BitmapSubtitleItem(
    val bitmap: Bitmap,
    val destX: Int,
    val destY: Int,
    val srcRect: Rect? = null,
    val clipRect: Rect? = null,
)

internal data class BitmapSubtitleFrame(
    val ptsMs: Long,
    val endMs: Long = Long.MAX_VALUE, // Long.MAX_VALUE = until next PGS PCS clears it
    val canvasWidth: Int,
    val canvasHeight: Int,
    val items: List<BitmapSubtitleItem>,
)

/**
 * 蓝光 PGS (Presentation Graphic Stream) 解析与流式渲染器：
 * - **内封 MKV/TS PGS**：通过 [pushEmbeddedSegment] 接收 `UvuSubtitleRenderer` 送来的原始 PGS 段；
 * - **外挂 200+ MiB `.sup`**：挂载 [MediaByteSource]，**绝不整文件扫描/落盘**，通过按需二分查找 Seek
 *   （探中点 → 向后 ≤64 KiB 校验连续 `'PG'` `0x50 0x47` 魔数与下一段头 → 读 90kHz PTS → 回扫至最近 `0x80` Epoch Start / `0x40` Acquisition Point）
 *   + 播中 64 KiB 顺序流式预读，实现 `<100ms` 开播、`<200ms` Seek、`<8 MiB` 常驻内存；
 * - 完整支持分片多包 ODS（`0x80`/`0x00`/`0x40`）、多对象 PCS/WDS、`cropped_flag`、空 PCS 显式清屏、
 *   BT.709(`w>=1280`)/BT.601 调色板转换，且 `hdrDimmer` 仅乘 RGB 绝不乘 Alpha。
 */
internal class StreamingPgsRenderer : AutoCloseable {

    companion object {
        private const val SEG_PDS = 0x14
        private const val SEG_ODS = 0x15
        private const val SEG_PCS = 0x16
        private const val SEG_WDS = 0x17
        private const val SEG_END = 0x80

        private const val COMP_STATE_NORMAL = 0x00
        private const val COMP_STATE_ACQUISITION = 0x40
        private const val COMP_STATE_EPOCH_START = 0x80

        private const val STREAM_CHUNK_BYTES = 64 * 1024
        private const val SYNC_SCAN_LIMIT_BYTES = 132 * 1024
        private const val BACKSCAN_WINDOW_BYTES = 256 * 1024
        private const val MAX_BACKSCAN_WINDOWS = 4
        private const val MAX_RESYNC_SKIP_BYTES = 256 * 1024
        private const val MAX_DISPLAY_SET_CACHE = 128

        /** YCbCrA -> 预乘 ARGB（`w >= 1280` 用 BT.709，否则 BT.601；`hdrDimmer` 仅压 RGB 绝不压 Alpha）。 */
        internal fun ycrcbaToPremulArgb(
            y: Int,
            cr: Int,
            cb: Int,
            alpha: Int,
            useBt709: Boolean,
            hdrDimmer: Float,
        ): Int {
            if (alpha <= 0) return 0
            val yf = (y - 16).coerceAtLeast(0).toFloat() * 1.1643835f
            val crf = (cr - 128).toFloat()
            val cbf = (cb - 128).toFloat()
            val rRaw: Float
            val gRaw: Float
            val bRaw: Float
            if (useBt709) {
                rRaw = yf + 1.792741f * crf
                gRaw = yf - 0.2132486f * cbf - 0.5329093f * crf
                bRaw = yf + 2.1124018f * cbf
            } else {
                rRaw = yf + 1.5960268f * crf
                gRaw = yf - 0.3917623f * cbf - 0.8129676f * crf
                bRaw = yf + 2.0172321f * cbf
            }
            val dim = hdrDimmer.coerceIn(0.1f, 1.0f)
            val r = (rRaw.coerceIn(0f, 255f) * dim).toInt().coerceIn(0, 255)
            val g = (gRaw.coerceIn(0f, 255f) * dim).toInt().coerceIn(0, 255)
            val b = (bRaw.coerceIn(0f, 255f) * dim).toInt().coerceIn(0, 255)
            val a = alpha.coerceIn(0, 255)
            return (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        /** Blu-ray PGS RLE 解码（返回调色板索引像素数组）。 */
        internal fun decodeRle(
            rle: ByteArray,
            width: Int,
            height: Int,
        ): ByteArray {
            val total = width * height
            val out = ByteArray(total)
            if (total <= 0) return out
            var pos = 0
            var x = 0
            var y = 0
            while (pos < rle.size && y < height) {
                val b = rle[pos++].toInt() and 0xFF
                if (b != 0) {
                    if (x < width) out[y * width + x] = b.toByte()
                    x++
                } else {
                    if (pos >= rle.size) break
                    val flag = rle[pos++].toInt() and 0xFF
                    if (flag == 0) {
                        // End of line
                        x = 0
                        y++
                    } else {
                        val isLong = (flag and 0x40) != 0
                        val hasColor = (flag and 0x80) != 0
                        var runLen = flag and 0x3F
                        if (isLong) {
                            if (pos >= rle.size) break
                            runLen = (runLen shl 8) or (rle[pos++].toInt() and 0xFF)
                        }
                        val color = if (hasColor) {
                            if (pos >= rle.size) break
                            rle[pos++].toInt() and 0xFF
                        } else {
                            0
                        }
                        val rowBase = y * width
                        val limit = (x + runLen).coerceAtMost(width)
                        if (color != 0) {
                            for (i in x until limit) {
                                out[rowBase + i] = color.toByte()
                            }
                        }
                        x += runLen
                    }
                }
            }
            return out
        }
    }

    private data class PgsWindow(val id: Int, val x: Int, val y: Int, val w: Int, val h: Int)
    private data class PgsCompObject(
        val objectId: Int,
        val windowId: Int,
        val x: Int,
        val y: Int,
        val cropped: Boolean,
        val cropX: Int,
        val cropY: Int,
        val cropW: Int,
        val cropH: Int,
    )
    private data class PgsObjectData(
        val id: Int,
        val width: Int,
        val height: Int,
        val indices: ByteArray,
    )
    private class PgsObjectBuilder(val id: Int, val expectedSize: Int, val width: Int, val height: Int) {
        val stream = ByteArrayOutputStream(expectedSize.coerceIn(256, 4 * 1024 * 1024))
    }

    private data class DecodedDisplaySet(
        val ptsMs: Long,
        val videoW: Int,
        val videoH: Int,
        val paletteId: Int,
        val paletteYCrCbA: IntArray, // packed [Y<<24 | Cr<<16 | Cb<<8 | A] * 256
        val windows: Map<Int, PgsWindow>,
        val objects: List<Pair<PgsCompObject, PgsObjectData>>,
    )

    // stateLock: 仅保护微秒级内存数据结构（供主线程 Choreographer 无阻塞读帧）
    // ioLock: 保护外部 .sup MediaByteSource 流式读/二分查找（严禁在持有 stateLock 时执行网络 I/O）
    private val stateLock = Any()
    private val ioLock = Any()
    private val palettes = HashMap<Int, IntArray>() // paletteId -> 256 packed YCrCbA entries
    private val windows = HashMap<Int, PgsWindow>()
    private val objects = HashMap<Int, PgsObjectData>()
    private val pendingOds = HashMap<Int, PgsObjectBuilder>()

    // Pending current PCS being assembled until SEG_END
    private var curPtsMs: Long = -1L
    private var curVideoW: Int = 1920
    private var curVideoH: Int = 1080
    private var curPaletteId: Int = 0
    private var curCompObjects: List<PgsCompObject> = emptyList()
    private var hasPendingPcs = false

    // Bounded decoded display-set queue (PTS-ordered)
    private val displaySets = TreeMap<Long, DecodedDisplaySet>()
    private var lastQueriedPtsMs: Long = Long.MIN_VALUE

    // External streaming .sup state (guarded by ioLock; volatile summary flags for lock-free main-thread checks)
    @Volatile private var externalSource: MediaByteSource? = null
    @Volatile private var streamEof: Boolean = false
    @Volatile private var lastStreamReadPtsMs: Long = Long.MIN_VALUE
    private var streamOffset: Long = 0L
    private var streamBuf = ByteArray(STREAM_CHUNK_BYTES)
    private var streamBufPos = 0
    private var streamBufLen = 0

    // Cached rendered frame (rebuilt only when display-set or hdrDimmer changes; guarded by stateLock)
    private var lastRenderedPts: Long = Long.MIN_VALUE
    private var lastRenderedDimmer: Float = Float.NaN
    private var cachedFrame: BitmapSubtitleFrame? = null

    val hasExternalSource: Boolean
        get() = externalSource != null

    fun needsExternalPrefetch(timeMs: Long): Boolean {
        if (externalSource == null || streamEof) return false
        return lastStreamReadPtsMs < timeMs + 1_500L
    }

    fun attachExternalSup(source: MediaByteSource) {
        synchronized(ioLock) {
            runCatching { externalSource?.close() }
            synchronized(stateLock) {
                clearInternalLocked()
            }
            externalSource = source
            streamOffset = 0L
            streamBufPos = 0
            streamBufLen = 0
            streamEof = false
            lastStreamReadPtsMs = Long.MIN_VALUE
        }
    }

    /** 接收内封 MKV/TS 的原始 PGS 样本（样本可包含 1 个或多个 `[type(1B), len(2B), payload]` 段）。 */
    fun pushEmbeddedSample(ptsMs: Long, data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        synchronized(stateLock) {
            var pos = offset
            val end = (offset + length).coerceAtMost(data.size)
            var segCount = 0
            var sawEnd = false
            var sawPayloadAfterPcs = false
            while (pos + 3 <= end) {
                val segType = data[pos].toInt() and 0xFF
                val segLen = ((data[pos + 1].toInt() and 0xFF) shl 8) or (data[pos + 2].toInt() and 0xFF)
                pos += 3
                if (pos + segLen > end) break
                segCount++
                if (segType == SEG_END) {
                    sawEnd = true
                } else if (hasPendingPcs && (segType == SEG_WDS || segType == SEG_PDS || segType == SEG_ODS)) {
                    sawPayloadAfterPcs = true
                }
                processSegmentLocked(ptsMs, segType, data, pos, segLen)
                pos += segLen
            }
            // 严禁在单段非空 PCS 上过早提交（否则标准 MKV/TS 后续 WDS/PDS/ODS/0x80 会被丢弃）；
            // 仅在多段打包样本含后续数据却省略 0x80 END，或空 PCS 清屏段未带 0x80 时补提。
            if (!sawEnd && hasPendingPcs && (curCompObjects.isEmpty() || (segCount > 1 && sawPayloadAfterPcs))) {
                commitDisplaySetLocked()
            }
        }
    }

    /** 主线程无阻塞 Seek 重置：立即清空已解码显示队列与位图缓存，不做任何网络/磁盘 I/O。 */
    fun resetForSeekSync() {
        synchronized(stateLock) {
            resetDecoderStateLocked()
            displaySets.clear()
            lastQueriedPtsMs = Long.MIN_VALUE
            invalidateFrameCacheLocked()
        }
    }

    /** 后台线程流式预读至覆盖 `targetPtsMs + 2500ms`（不阻塞主线程锁）；返回是否有新显示集入队。 */
    fun prefetchExternalTo(targetPtsMs: Long): Boolean {
        synchronized(ioLock) {
            val src = externalSource ?: return false
            if (streamEof && lastStreamReadPtsMs >= targetPtsMs) return false
            return advanceExternalStreamOnIoLocked(src, targetPtsMs + 2_500L)
        }
    }

    /** Seek 清空已解码状态，并对外部 `.sup` 执行 O(log N) 二分查找定位到最近 Epoch Start（请在后台线程调用）。 */
    fun seekTo(targetPtsMs: Long) {
        synchronized(ioLock) {
            resetForSeekSync()
            val src = externalSource ?: return
            val seekOff = binarySearchSupOffsetLocked(src, targetPtsMs)
            streamOffset = seekOff
            streamBufPos = 0
            streamBufLen = 0
            streamEof = false
            lastStreamReadPtsMs = Long.MIN_VALUE
            // 立即流读至覆盖 targetPtsMs，保证 Seek 后首帧即可出图
            advanceExternalStreamOnIoLocked(src, targetPtsMs + 500L)
        }
    }

    /**
     * 查询 `timeMs` 时刻应显示的 PGS 位图帧（无变化时复用缓存，空 PCS 返回 empty items 清屏）。
     * @param allowExternalIo 主线程渲染请传 `false`（纯内存 O(log N) 查询，绝不触发网络 I/O）。
     */
    fun getFrameAt(timeMs: Long, hdrDimmer: Float, allowExternalIo: Boolean = true): BitmapSubtitleFrame? {
        if (allowExternalIo && needsExternalPrefetch(timeMs)) {
            prefetchExternalTo(timeMs)
        }
        synchronized(stateLock) {
            lastQueriedPtsMs = timeMs
            val entry = displaySets.floorEntry(timeMs) ?: return null
            val ds = entry.value
            if (ds.ptsMs == lastRenderedPts && hdrDimmer == lastRenderedDimmer) {
                return cachedFrame
            }
            invalidateFrameCacheLocked()
            val frame = renderDisplaySetLocked(ds, hdrDimmer)
            lastRenderedPts = ds.ptsMs
            lastRenderedDimmer = hdrDimmer
            cachedFrame = frame
            return frame
        }
    }

    fun clear() {
        synchronized(stateLock) {
            clearInternalLocked()
        }
    }

    override fun close() {
        val oldSrc = externalSource
        externalSource = null
        streamEof = true
        runCatching { oldSrc?.abort() }
        synchronized(stateLock) {
            clearInternalLocked()
        }
        synchronized(ioLock) {
            runCatching { oldSrc?.close() }
            streamOffset = 0L
            streamBufPos = 0
            streamBufLen = 0
            lastStreamReadPtsMs = Long.MIN_VALUE
        }
    }

    // ==================== External .sup Binary-Search Seek & Sequential Stream ====================

    /**
     * 对外部 `.sup` 文件执行按需二分查找（不建立全局索引，O(log N) 随机读）：
     * 1. 二分定位最后一个 `pts <= targetPtsMs` 的合法 `'PG'` 段；
     * 2. 从该位置向前按 64 KiB 块回扫，定位最近的 `Epoch Start (0x80)` 或 `Acquisition Point (0x40)` PCS，
     *    确保调色板和对象状态完整无缺。
     */
    internal fun binarySearchSupOffsetLocked(source: MediaByteSource, targetPtsMs: Long): Long {
        val fileLen = source.length
        if (fileLen <= 13L || targetPtsMs <= 0L) return 0L

        var lo = 0L
        var hi = fileLen
        var bestPos = 0L
        val scanBuf = ByteArray(SYNC_SCAN_LIMIT_BYTES)

        repeat(24) {
            if (hi - lo <= SYNC_SCAN_LIMIT_BYTES.toLong()) return@repeat
            val mid = lo + (hi - lo) / 2L
            val sync = findNextValidPgSegment(source, mid, fileLen, scanBuf)
            if (sync == null) {
                hi = mid
                return@repeat
            }
            if (sync.ptsMs <= targetPtsMs) {
                bestPos = sync.offset
                lo = sync.offset + 13L
            } else {
                hi = mid
            }
        }

        // 在缩小后的 [lo, hi]（<= 64 KiB）区间内单次读入内存做精确线性微调，定位最后一个 pts <= targetPtsMs 的段
        val refineLen = (hi - lo).coerceIn(0L, SYNC_SCAN_LIMIT_BYTES.toLong()).toInt()
        if (refineLen >= 13) {
            val got = readFullyAt(source, lo, scanBuf, refineLen)
            var rel = 0
            while (rel + 13 <= got) {
                val seg = findNextValidPgSegmentInBuffer(scanBuf, rel, got, lo, fileLen, source) ?: break
                if (seg.offset >= hi || seg.ptsMs > targetPtsMs) break
                bestPos = seg.offset
                val nextRel = ((seg.offset - lo) + 13L + seg.segLen).toInt()
                if (nextRel <= rel) break
                rel = nextRel
            }
        }

        // 有界扩窗回扫（最多 4 x 256 KiB = 1 MiB）寻找最近 Epoch Start (0x80) 或 Acquisition Point (0x40) PCS；
        // 若仍未命中，对齐到窗口内首个合法 PCS 或合法 'PG' 段（绝不落在未对齐的 ODS 中间）。
        var epochPos = -1L
        var fallbackAlignedPos = -1L
        var windowEnd = bestPos
        for (w in 0 until MAX_BACKSCAN_WINDOWS) {
            val backStart = (windowEnd - BACKSCAN_WINDOW_BYTES.toLong()).coerceAtLeast(0L)
            val backReadLen = ((windowEnd - backStart) + 32L).coerceAtMost(fileLen - backStart).toInt()
            if (backReadLen >= 13) {
                val backBuf = ByteArray(backReadLen)
                val got = readFullyAt(source, backStart, backBuf, backReadLen)
                var rel = 0
                while (rel + 13 <= got) {
                    val seg = findNextValidPgSegmentInBuffer(backBuf, rel, got, backStart, fileLen, source) ?: break
                    if (seg.offset > windowEnd) break
                    if (fallbackAlignedPos < 0L || seg.offset < fallbackAlignedPos) {
                        if (seg.segType == SEG_PCS || fallbackAlignedPos < 0L) {
                            fallbackAlignedPos = seg.offset
                        }
                    }
                    if (seg.segType == SEG_PCS && seg.ptsMs <= targetPtsMs) {
                        val pcsStateRel = (seg.offset - backStart).toInt() + 13 + 7
                        val compState = if (pcsStateRel < got) {
                            backBuf[pcsStateRel].toInt() and 0xFF
                        } else {
                            readPcsCompositionState(source, seg.offset)
                        }
                        if (compState == COMP_STATE_EPOCH_START || compState == COMP_STATE_ACQUISITION) {
                            epochPos = seg.offset
                        }
                    }
                    val nextRel = ((seg.offset - backStart) + 13L + seg.segLen).toInt()
                    if (nextRel <= rel) break
                    rel = nextRel
                }
            }
            if (epochPos >= 0L || backStart == 0L) break
            windowEnd = backStart
        }
        return when {
            epochPos >= 0L -> epochPos
            fallbackAlignedPos >= 0L -> fallbackAlignedPos
            else -> bestPos
        }
    }

    private data class SyncedPgSegment(val offset: Long, val ptsMs: Long, val segType: Int, val segLen: Int)

    private fun findNextValidPgSegment(
        source: MediaByteSource,
        startOffset: Long,
        fileLen: Long,
        buf: ByteArray,
    ): SyncedPgSegment? {
        val toRead = (fileLen - startOffset).coerceAtMost(buf.size.toLong()).toInt()
        if (toRead < 13) return null
        val got = readFullyAt(source, startOffset, buf, toRead)
        if (got < 13) return null
        return findNextValidPgSegmentInBuffer(buf, 0, got, startOffset, fileLen, source)
    }

    private fun findNextValidPgSegmentInBuffer(
        buf: ByteArray,
        startIdx: Int,
        got: Int,
        bufBaseOffset: Long,
        fileLen: Long,
        source: MediaByteSource,
    ): SyncedPgSegment? {
        if (got - startIdx < 13) return null
        val verify = ByteArray(2)
        for (i in startIdx..(got - 13)) {
            if (buf[i] != 0x50.toByte() || buf[i + 1] != 0x47.toByte()) continue
            val segType = buf[i + 10].toInt() and 0xFF
            if (!isValidSegmentType(segType)) continue
            val segLen = ((buf[i + 11].toInt() and 0xFF) shl 8) or (buf[i + 12].toInt() and 0xFF)
            val absOff = bufBaseOffset + i
            val nextOff = absOff + 13L + segLen
            if (nextOff > fileLen) continue
            // 校验下一段魔数也是 'PG'（或恰好到达 EOF），彻底排除 ODS 载荷内部偶然出现 0x50 0x47 的误同步
            val nextValid = if (nextOff == fileLen) {
                true
            } else if (i + 13 + segLen + 2 <= got) {
                buf[i + 13 + segLen] == 0x50.toByte() && buf[i + 13 + segLen + 1] == 0x47.toByte()
            } else {
                readFullyAt(source, nextOff, verify, 2) == 2 &&
                    verify[0] == 0x50.toByte() && verify[1] == 0x47.toByte()
            }
            if (!nextValid) continue
            val pts90k = u32be(buf, i + 2)
            return SyncedPgSegment(
                offset = absOff,
                ptsMs = (pts90k * 1000L) / 90_000L,
                segType = segType,
                segLen = segLen,
            )
        }
        return null
    }

    private fun readPcsCompositionState(source: MediaByteSource, pgOffset: Long): Int {
        val tmp = ByteArray(1)
        return if (readFullyAt(source, pgOffset + 13L + 7L, tmp, 1) == 1) {
            tmp[0].toInt() and 0xFF
        } else {
            -1
        }
    }

    private fun advanceExternalStreamOnIoLocked(source: MediaByteSource, targetPtsMs: Long): Boolean {
        val fileLen = source.length
        if (fileLen <= 0L) {
            streamEof = true
            return false
        }
        var segmentsRead = 0
        var skippedBytes = 0
        var resyncing = false
        var committedAny = false
        while (segmentsRead < 2048) {
            if (externalSource !== source) break
            if (!ensureStreamBytesLocked(source, fileLen, 13)) {
                streamEof = true
                break
            }
            if (streamBuf[streamBufPos] != 0x50.toByte() || streamBuf[streamBufPos + 1] != 0x47.toByte()) {
                streamBufPos++
                skippedBytes++
                resyncing = true
                if (skippedBytes > MAX_RESYNC_SKIP_BYTES) {
                    streamEof = true
                    break
                }
                continue
            }
            val pts90k = u32be(streamBuf, streamBufPos + 2)
            val ptsMs = (pts90k * 1000L) / 90_000L
            val segType = streamBuf[streamBufPos + 10].toInt() and 0xFF
            val segLen = ((streamBuf[streamBufPos + 11].toInt() and 0xFF) shl 8) or
                (streamBuf[streamBufPos + 12].toInt() and 0xFF)
            if (!isValidSegmentType(segType)) {
                streamBufPos++
                skippedBytes++
                resyncing = true
                if (skippedBytes > MAX_RESYNC_SKIP_BYTES) {
                    streamEof = true
                    break
                }
                continue
            }
            val segTotal = 13 + segLen
            if (!ensureStreamBytesLocked(source, fileLen, segTotal)) {
                streamEof = true
                break
            }
            if (resyncing) {
                // 重同步阶段校验下一段魔数也是 'PG'（或恰好到达 EOF），防止 ODS 载荷内偶然 0x50 0x47 误同步
                val hasNext = ensureStreamBytesLocked(source, fileLen, segTotal + 2)
                if (hasNext) {
                    val nextOk = streamBuf[streamBufPos + segTotal] == 0x50.toByte() &&
                        streamBuf[streamBufPos + segTotal + 1] == 0x47.toByte()
                    if (!nextOk) {
                        streamBufPos++
                        skippedBytes++
                        if (skippedBytes > MAX_RESYNC_SKIP_BYTES) {
                            streamEof = true
                            break
                        }
                        continue
                    }
                }
                resyncing = false
                skippedBytes = 0
            }

            synchronized(stateLock) {
                if (externalSource === source) {
                    processSegmentLocked(ptsMs, segType, streamBuf, streamBufPos + 13, segLen)
                    if (segType == SEG_END) committedAny = true
                }
            }
            streamBufPos += segTotal
            lastStreamReadPtsMs = ptsMs
            segmentsRead++

            if (segType == SEG_END && ptsMs > targetPtsMs) {
                break
            }
        }
        return committedAny
    }

    private fun ensureStreamBytesLocked(source: MediaByteSource, fileLen: Long, needed: Int): Boolean {
        val avail = streamBufLen - streamBufPos
        if (avail >= needed) return true
        if (needed > streamBuf.size) {
            val grown = ByteArray(needed.coerceAtLeast(STREAM_CHUNK_BYTES))
            if (avail > 0) System.arraycopy(streamBuf, streamBufPos, grown, 0, avail)
            streamBuf = grown
            streamBufPos = 0
            streamBufLen = avail
        } else if (streamBufPos > 0) {
            if (avail > 0) System.arraycopy(streamBuf, streamBufPos, streamBuf, 0, avail)
            streamBufPos = 0
            streamBufLen = avail
        }
        while (streamBufLen < needed && streamOffset < fileLen) {
            val space = streamBuf.size - streamBufLen
            val n = source.readAt(streamOffset, streamBuf, streamBufLen, space)
            if (n <= 0) break
            streamBufLen += n
            streamOffset += n
        }
        return (streamBufLen - streamBufPos) >= needed
    }

    // ==================== PGS State Machine ====================

    private fun processSegmentLocked(ptsMs: Long, segType: Int, buf: ByteArray, off: Int, len: Int) {
        when (segType) {
            SEG_PCS -> parsePcsLocked(ptsMs, buf, off, len)
            SEG_WDS -> parseWdsLocked(buf, off, len)
            SEG_PDS -> parsePdsLocked(buf, off, len)
            SEG_ODS -> parseOdsLocked(buf, off, len)
            SEG_END -> commitDisplaySetLocked()
        }
    }

    private fun parsePcsLocked(ptsMs: Long, buf: ByteArray, off: Int, len: Int) {
        if (len < 11) return
        // 若上一显示集省略了 0x80 END 且当前是更新 PTS 的新 PCS，先将上一显示集提交入队
        if (hasPendingPcs && ptsMs > curPtsMs) {
            commitDisplaySetLocked()
        }
        val videoW = u16be(buf, off).coerceAtLeast(1)
        val videoH = u16be(buf, off + 2).coerceAtLeast(1)
        val compState = buf[off + 7].toInt() and 0xFF
        val paletteId = buf[off + 9].toInt() and 0xFF
        val objectCount = buf[off + 10].toInt() and 0xFF

        if (compState == COMP_STATE_EPOCH_START) {
            palettes.clear()
            windows.clear()
            objects.clear()
            pendingOds.clear()
        }

        val parsedObjects = ArrayList<PgsCompObject>(objectCount)
        var pos = off + 11
        val end = off + len
        repeat(objectCount) {
            if (pos + 8 > end) return@repeat
            val objId = u16be(buf, pos)
            val winId = buf[pos + 2].toInt() and 0xFF
            val flags = buf[pos + 3].toInt() and 0xFF
            val cropped = (flags and 0x80) != 0
            val x = u16be(buf, pos + 4)
            val y = u16be(buf, pos + 6)
            pos += 8
            var cx = 0
            var cy = 0
            var cw = 0
            var ch = 0
            if (cropped && pos + 8 <= end) {
                cx = u16be(buf, pos)
                cy = u16be(buf, pos + 2)
                cw = u16be(buf, pos + 4)
                ch = u16be(buf, pos + 6)
                pos += 8
            }
            parsedObjects += PgsCompObject(objId, winId, x, y, cropped, cx, cy, cw, ch)
        }

        curPtsMs = ptsMs
        curVideoW = videoW
        curVideoH = videoH
        curPaletteId = paletteId
        curCompObjects = parsedObjects
        hasPendingPcs = true
    }

    private fun parseWdsLocked(buf: ByteArray, off: Int, len: Int) {
        if (len < 1) return
        val count = buf[off].toInt() and 0xFF
        var pos = off + 1
        val end = off + len
        repeat(count) {
            if (pos + 9 > end) return@repeat
            val id = buf[pos].toInt() and 0xFF
            val x = u16be(buf, pos + 1)
            val y = u16be(buf, pos + 3)
            val w = u16be(buf, pos + 5)
            val h = u16be(buf, pos + 7)
            windows[id] = PgsWindow(id, x, y, w, h)
            pos += 9
        }
    }

    private fun parsePdsLocked(buf: ByteArray, off: Int, len: Int) {
        if (len < 2) return
        val paletteId = buf[off].toInt() and 0xFF
        val table = palettes.getOrPut(paletteId) { IntArray(256) }
        var pos = off + 2
        val end = off + len
        while (pos + 5 <= end) {
            val idx = buf[pos].toInt() and 0xFF
            val y = buf[pos + 1].toInt() and 0xFF
            val cr = buf[pos + 2].toInt() and 0xFF
            val cb = buf[pos + 3].toInt() and 0xFF
            val alpha = buf[pos + 4].toInt() and 0xFF
            table[idx] = (y shl 24) or (cr shl 16) or (cb shl 8) or alpha
            pos += 5
        }
    }

    private fun parseOdsLocked(buf: ByteArray, off: Int, len: Int) {
        if (len < 4) return
        val objId = u16be(buf, off)
        val seqFlag = buf[off + 3].toInt() and 0xFF
        val isFirst = (seqFlag and 0x80) != 0
        val isLast = (seqFlag and 0x40) != 0

        if (isFirst) {
            if (len < 11) return
            val dataLen24 = ((buf[off + 4].toInt() and 0xFF) shl 16) or
                ((buf[off + 5].toInt() and 0xFF) shl 8) or
                (buf[off + 6].toInt() and 0xFF)
            val width = u16be(buf, off + 7)
            val height = u16be(buf, off + 9)
            if (width <= 0 || height <= 0 || width > 4096 || height > 4096) return
            val payloadLen = len - 11
            if (isLast) {
                val rle = ByteArray(payloadLen)
                System.arraycopy(buf, off + 11, rle, 0, payloadLen)
                objects[objId] = PgsObjectData(objId, width, height, decodeRle(rle, width, height))
                pendingOds.remove(objId)
            } else {
                val builder = PgsObjectBuilder(objId, (dataLen24 - 4).coerceAtLeast(payloadLen), width, height)
                builder.stream.write(buf, off + 11, payloadLen)
                pendingOds[objId] = builder
            }
        } else {
            val builder = pendingOds[objId] ?: return
            val payloadLen = len - 4
            if (payloadLen > 0) {
                builder.stream.write(buf, off + 4, payloadLen)
            }
            if (isLast) {
                val rle = builder.stream.toByteArray()
                objects[objId] = PgsObjectData(objId, builder.width, builder.height, decodeRle(rle, builder.width, builder.height))
                pendingOds.remove(objId)
            }
        }
    }

    private fun commitDisplaySetLocked() {
        if (!hasPendingPcs) return
        hasPendingPcs = false
        val palCopy = palettes[curPaletteId]?.copyOf() ?: IntArray(256)
        val resolved = curCompObjects.mapNotNull { co ->
            val od = objects[co.objectId] ?: return@mapNotNull null
            co to od
        }
        val ds = DecodedDisplaySet(
            ptsMs = curPtsMs,
            videoW = curVideoW,
            videoH = curVideoH,
            paletteId = curPaletteId,
            paletteYCrCbA = palCopy,
            windows = HashMap(windows),
            objects = resolved,
        )
        displaySets[ds.ptsMs] = ds
        if (displaySets.size > MAX_DISPLAY_SET_CACHE) {
            val newestPts = displaySets.lastKey()
            val safeFloor = if (lastQueriedPtsMs != Long.MIN_VALUE) {
                minOf(lastQueriedPtsMs, newestPts - 5_000L)
            } else {
                newestPts - 5_000L
            }
            val hardMax = MAX_DISPLAY_SET_CACHE * 4
            while (displaySets.size > MAX_DISPLAY_SET_CACHE) {
                val oldestKey = displaySets.firstKey()
                if (oldestKey >= safeFloor && displaySets.size <= hardMax) break
                displaySets.pollFirstEntry()
            }
        }
    }

    private fun renderDisplaySetLocked(ds: DecodedDisplaySet, hdrDimmer: Float): BitmapSubtitleFrame {
        if (ds.objects.isEmpty()) {
            return BitmapSubtitleFrame(
                ptsMs = ds.ptsMs,
                canvasWidth = ds.videoW,
                canvasHeight = ds.videoH,
                items = emptyList(),
            )
        }
        val useBt709 = ds.videoW >= 1280
        val argbPalette = IntArray(256) { i ->
            val packed = ds.paletteYCrCbA[i]
            ycrcbaToPremulArgb(
                y = (packed ushr 24) and 0xFF,
                cr = (packed ushr 16) and 0xFF,
                cb = (packed ushr 8) and 0xFF,
                alpha = packed and 0xFF,
                useBt709 = useBt709,
                hdrDimmer = hdrDimmer,
            )
        }

        val items = ArrayList<BitmapSubtitleItem>(ds.objects.size)
        for ((co, od) in ds.objects) {
            val pixels = IntArray(od.width * od.height) { idx ->
                argbPalette[od.indices[idx].toInt() and 0xFF]
            }
            val bmp = Bitmap.createBitmap(pixels, od.width, od.height, Bitmap.Config.ARGB_8888)
            val srcRect = if (co.cropped && co.cropW > 0 && co.cropH > 0) {
                Rect(
                    co.cropX.coerceIn(0, od.width),
                    co.cropY.coerceIn(0, od.height),
                    (co.cropX + co.cropW).coerceIn(0, od.width),
                    (co.cropY + co.cropH).coerceIn(0, od.height),
                )
            } else {
                null
            }
            val clipRect = ds.windows[co.windowId]?.let { w ->
                Rect(w.x, w.y, w.x + w.w, w.y + w.h)
            }
            items += BitmapSubtitleItem(
                bitmap = bmp,
                destX = co.x,
                destY = co.y,
                srcRect = srcRect,
                clipRect = clipRect,
            )
        }
        return BitmapSubtitleFrame(
            ptsMs = ds.ptsMs,
            canvasWidth = ds.videoW,
            canvasHeight = ds.videoH,
            items = items,
        )
    }

    private fun resetDecoderStateLocked() {
        palettes.clear()
        windows.clear()
        objects.clear()
        pendingOds.clear()
        hasPendingPcs = false
        curCompObjects = emptyList()
    }

    private fun clearInternalLocked() {
        resetDecoderStateLocked()
        displaySets.clear()
        lastQueriedPtsMs = Long.MIN_VALUE
        invalidateFrameCacheLocked()
    }

    private fun invalidateFrameCacheLocked() {
        // 不跨线程调用 Bitmap.recycle()，防止 SubtitleCanvasView.onDraw 竞争崩溃；
        // API 26+ NativeAllocationRegistry 会在视图替换引用后立即回收原生像素内存。
        cachedFrame = null
        lastRenderedPts = Long.MIN_VALUE
        lastRenderedDimmer = Float.NaN
    }

    private fun isValidSegmentType(t: Int): Boolean =
        t == SEG_PDS || t == SEG_ODS || t == SEG_PCS || t == SEG_WDS || t == SEG_END

    private fun u16be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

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
