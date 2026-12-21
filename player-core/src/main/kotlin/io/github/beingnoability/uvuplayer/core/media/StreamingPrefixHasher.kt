package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.util.Crypto
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream

internal object StreamingPrefixHasher {
    const val STREAM_BUFFER_BYTES = 16 * 1024
    const val DEFAULT_PREFIX_HASH_MAX_BYTES = 16L * 1024L * 1024L

    suspend fun hashStreamPrefix(input: InputStream, maxBytes: Long): Pair<Long, String> {
        val acc = Crypto.md5Accumulator()
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var hashed = 0L
        while (hashed < maxBytes) {
            currentCoroutineContext().ensureActive()
            val want = minOf(buf.size.toLong(), maxBytes - hashed).toInt()
            val read = input.read(buf, 0, want)
            if (read < 0) break
            if (read == 0) continue
            acc.update(buf, 0, read)
            hashed += read
        }
        return hashed to acc.hexDigest()
    }

    suspend fun countRemainingAndTotal(input: InputStream, alreadyRead: Long): Long {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var total = alreadyRead
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read < 0) break
            total += read
        }
        return total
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
