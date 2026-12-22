package io.github.beingnoability.uvuplayer.core.media

import java.io.InputStream
import java.io.OutputStream

internal const val MAX_EXTERNAL_SUBTITLE_BYTES: Long = 16L * 1024L * 1024L
internal const val MAX_BITMAP_SUBTITLE_BYTES: Long = 200L * 1024L * 1024L

internal fun maxExternalSubtitleBytesFor(fileName: String?): Long {
    val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return if (ext == "sup") MAX_BITMAP_SUBTITLE_BYTES else MAX_EXTERNAL_SUBTITLE_BYTES
}

internal class ExternalSubtitleTooLargeException(
    maxBytes: Long = MAX_EXTERNAL_SUBTITLE_BYTES,
) : IllegalArgumentException("External subtitle exceeds ${maxBytes / (1024L * 1024L)} MiB limit")

/** 复制主体后额外探测一个字节，恰好等于上限可成功，超过一字节必须失败。 */
internal fun InputStream.copyExternalSubtitleTo(
    output: OutputStream,
    maxBytes: Long = MAX_EXTERNAL_SUBTITLE_BYTES,
): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (total < maxBytes) {
        val remaining = (maxBytes - total).coerceAtMost(buffer.size.toLong()).toInt()
        val read = read(buffer, 0, remaining)
        if (read < 0) return total
        if (read == 0) continue
        output.write(buffer, 0, read)
        total += read
    }
    if (read() >= 0) throw ExternalSubtitleTooLargeException(maxBytes)
    return total
}
