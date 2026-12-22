package io.github.beingnoability.uvuplayer.core.media

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.RandomAccessFile

internal object StreamingPrefixHasher {
    const val STREAM_BUFFER_BYTES = 16 * 1024
    const val DEFAULT_WINDOW_MAX_BYTES = 16L * 1024L * 1024L

    suspend fun streamInputStream(
        input: InputStream,
        skipBytes: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): Long {
        if (maxBytes <= 0L) return 0L
        var toSkip = skipBytes.coerceAtLeast(0L)
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        while (toSkip > 0L) {
            currentCoroutineContext().ensureActive()
            val skipped = input.skip(toSkip)
            if (skipped > 0L) {
                toSkip -= skipped
            } else {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), toSkip).toInt())
                if (n <= 0) return 0L
                toSkip -= n
            }
        }
        var total = 0L
        while (total < maxBytes) {
            currentCoroutineContext().ensureActive()
            val want = minOf(buf.size.toLong(), maxBytes - total).toInt()
            val read = input.read(buf, 0, want)
            if (read < 0) break
            if (read == 0) continue
            onChunk(buf, read)
            total += read
        }
        return total
    }

    suspend fun streamRandomAccessFile(
        raf: RandomAccessFile,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): Pair<Long, Long>? {
        val totalSize = raf.length()
        if (totalSize <= 0L || maxBytes <= 0L) return null
        val start = if (offset < 0L) (totalSize + offset).coerceAtLeast(0L) else offset
        if (start >= totalSize) return null
        val limit = minOf(maxBytes, totalSize - start)
        raf.seek(start)
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var readTotal = 0L
        while (readTotal < limit) {
            currentCoroutineContext().ensureActive()
            val want = minOf(buf.size.toLong(), limit - readTotal).toInt()
            val n = raf.read(buf, 0, want)
            if (n <= 0) break
            onChunk(buf, n)
            readTotal += n
        }
        return if (readTotal <= 0L) null else readTotal to totalSize
    }

    fun parseContentRangeTotal(contentRange: String?): Long? {
        val raw = contentRange?.trim() ?: return null
        val slash = raw.lastIndexOf('/')
        if (slash < 0 || slash == raw.lastIndex) return null
        val totalPart = raw.substring(slash + 1).trim()
        if (totalPart == "*") return null
        return totalPart.toLongOrNull()?.takeIf { it > 0L }
    }
}
