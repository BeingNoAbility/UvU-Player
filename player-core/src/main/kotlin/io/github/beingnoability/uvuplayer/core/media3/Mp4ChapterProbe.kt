package io.github.beingnoability.uvuplayer.core.media3

import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import java.nio.charset.StandardCharsets

/**
 * 有界 ISO BMFF / MP4 Nero `udta -> chpl` 章节探测器：
 * - 严格限制嵌套深度、遍历步数、单段/总读取字节数、章节数与标题字节数，防御畸形/炸弹盒；
 * - 显式拒绝 `boxSize == 0`、`boxSize < hdrLen`、64 位溢出与负时间戳，任何短读安全截断并返回已解析有效子集。
 */
internal object Mp4ChapterProbe {

    internal const val MAX_MP4_BOX_DEPTH: Int = 12
    internal const val MAX_MP4_BOX_STEPS: Int = 4096
    internal const val MAX_UDTA_READ_BYTES: Int = 128 * 1024
    internal const val MAX_CHAPTER_COUNT: Int = 128
    internal const val MAX_CHAPTER_TITLE_BYTES: Int = 256
    internal const val MAX_TOTAL_READ_BYTES: Int = 2 * 1024 * 1024

    private class WalkBudget(maxTotalBytes: Int) {
        var remainingBytes: Int = maxTotalBytes.coerceIn(0, MAX_TOTAL_READ_BYTES)
        var stepsUsed: Int = 0
        var udtaBytesRead: Int = 0
    }

    fun parseUdtaChapters(
        source: MediaByteSource,
        udtaStart: Long,
        udtaEnd: Long,
        maxTotalBytesBudget: Int = MAX_TOTAL_READ_BYTES,
    ): List<ChapterInfo> {
        val fileLen = source.length
        if (fileLen <= 0L || udtaStart < 0L || udtaEnd <= udtaStart || udtaStart >= fileLen) {
            return emptyList()
        }
        val clampedEnd = udtaEnd.coerceAtMost(fileLen)
        val budget = WalkBudget(maxTotalBytesBudget)
        return walkUdtaForChapters(source, udtaStart, clampedEnd, depth = 0, budget = budget)
    }

    private fun walkUdtaForChapters(
        source: MediaByteSource,
        start: Long,
        end: Long,
        depth: Int,
        budget: WalkBudget,
    ): List<ChapterInfo> {
        if (depth > MAX_MP4_BOX_DEPTH || start < 0L || start >= end) return emptyList()
        var cursor = start
        val boxHdr = ByteArray(16)
        while (cursor < end && budget.stepsUsed < MAX_MP4_BOX_STEPS && budget.remainingBytes >= 8) {
            val remaining = end - cursor
            if (remaining < 8L) break
            budget.stepsUsed++

            val hdrReadReq = remaining.coerceAtMost(16L).toInt().coerceAtMost(budget.remainingBytes)
            if (hdrReadReq < 8) break
            val got = readBoundedAt(source, cursor, boxHdr, hdrReadReq, budget)
            if (got < 8) break

            val rawSize = u32be(boxHdr, 0)
            val boxType = String(boxHdr, 4, 4, StandardCharsets.US_ASCII)
            var hdrLen = 8L
            var boxSize = rawSize
            if (rawSize == 1L) {
                if (got < 16) break
                boxSize = u64be(boxHdr, 8)
                hdrLen = 16L
            }
            // Reject zero-size (non-advancing/malformed), sub-header, overflow, or out-of-bounds boxes.
            if (boxSize == 0L) break
            if (boxSize < hdrLen || boxSize > remaining) break
            val nextCursor = cursor + boxSize
            if (nextCursor <= cursor || nextCursor > end) break

            val childStart = cursor + hdrLen
            val childEnd = nextCursor
            when (boxType) {
                "chpl" -> {
                    val payloadSize = childEnd - childStart
                    val udtaRemaining = (MAX_UDTA_READ_BYTES - budget.udtaBytesRead).coerceAtLeast(0)
                    val readLen = payloadSize
                        .coerceAtMost(udtaRemaining.toLong())
                        .coerceAtMost(budget.remainingBytes.toLong())
                        .toInt()
                    if (readLen >= 5) {
                        val payload = ByteArray(readLen)
                        val payloadGot = readBoundedAt(source, childStart, payload, readLen, budget)
                        if (payloadGot >= 5) {
                            val parsed = parseChplPayload(payload, payloadGot)
                            if (parsed.isNotEmpty()) return parsed
                        }
                    }
                }
                "udta" -> {
                    val nested = walkUdtaForChapters(source, childStart, childEnd, depth + 1, budget)
                    if (nested.isNotEmpty()) return nested
                }
            }
            cursor = nextCursor
        }
        return emptyList()
    }

    /**
     * 解析 Nero `chpl` FullBox 载荷：
     * - version 1: 1B version + 3B flags + 4B reserved + 1B entryCount；
     * - version 0: 1B version + 3B flags + 1B entryCount；
     * - 每条：8B 无符号/非负 100ns 时间戳（`/ 10_000L` -> ms）+ 1B 标题长度 + UTF-8 标题字节。
     */
    internal fun parseChplPayload(buf: ByteArray, len: Int = buf.size): List<ChapterInfo> {
        val safeLen = len.coerceIn(0, buf.size)
        if (safeLen < 5) return emptyList()
        val version = buf[0].toInt() and 0xFF
        val entryCount: Int
        var pos: Int
        when (version) {
            1 -> {
                if (safeLen < 9) return emptyList()
                entryCount = buf[8].toInt() and 0xFF
                pos = 9
            }
            0 -> {
                entryCount = buf[4].toInt() and 0xFF
                pos = 5
            }
            else -> return emptyList()
        }
        val boundedCount = entryCount.coerceAtMost(MAX_CHAPTER_COUNT)
        if (boundedCount <= 0) return emptyList()

        val rawEntries = ArrayList<Pair<Long, String>>(boundedCount)
        for (i in 0 until boundedCount) {
            if (pos + 9 > safeLen) break
            val ts100ns = u64be(buf, pos)
            pos += 8
            val titleLen = buf[pos].toInt() and 0xFF
            pos += 1
            if (pos + titleLen > safeLen) break
            if (ts100ns >= 0L) {
                val timeMs = ts100ns / 10_000L
                val cappedTitleLen = titleLen.coerceAtMost(MAX_CHAPTER_TITLE_BYTES)
                val title = if (cappedTitleLen > 0) {
                    String(buf, pos, cappedTitleLen, StandardCharsets.UTF_8)
                        .replace('\u0000', ' ')
                        .trim()
                } else {
                    ""
                }
                rawEntries.add(timeMs to title)
            }
            pos += titleLen
        }
        return normalizeChapters(rawEntries)
    }

    private fun normalizeChapters(rawEntries: List<Pair<Long, String>>): List<ChapterInfo> {
        if (rawEntries.isEmpty()) return emptyList()
        val sorted = rawEntries.sortedBy { it.first }
        val deduped = LinkedHashMap<Long, String>(sorted.size)
        for ((timeMs, title) in sorted) {
            if (timeMs < 0L) continue
            val existing = deduped[timeMs]
            if (existing == null || (existing.isBlank() && title.isNotBlank())) {
                deduped[timeMs] = title
            }
            if (deduped.size >= MAX_CHAPTER_COUNT) break
        }
        val result = ArrayList<ChapterInfo>(deduped.size)
        var idx = 0
        for ((timeMs, title) in deduped) {
            result.add(
                ChapterInfo(
                    index = idx,
                    title = title.ifBlank { "Chapter ${idx + 1}" },
                    timeMs = timeMs,
                ),
            )
            idx++
        }
        return result
    }

    private fun readBoundedAt(
        source: MediaByteSource,
        offset: Long,
        dst: ByteArray,
        len: Int,
        budget: WalkBudget,
    ): Int {
        val allowed = len.coerceAtMost(budget.remainingBytes)
        if (allowed <= 0) return 0
        var total = 0
        while (total < allowed) {
            val r = source.readAt(offset + total, dst, total, allowed - total)
            if (r <= 0) break
            total += r
        }
        budget.remainingBytes = (budget.remainingBytes - total).coerceAtLeast(0)
        budget.udtaBytesRead += total
        return total
    }

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun u64be(b: ByteArray, off: Int): Long =
        (u32be(b, off) shl 32) or u32be(b, off + 4)
}
