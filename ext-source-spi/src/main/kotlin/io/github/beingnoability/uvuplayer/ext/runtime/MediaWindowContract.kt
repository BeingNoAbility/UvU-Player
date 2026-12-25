package io.github.beingnoability.uvuplayer.ext.runtime

/** 流式媒体窗口读取单次上限（16 MiB，兼容前缀指纹且零大数组堆分配）。 */
public const val MEDIA_WINDOW_MAX_BYTES: Long = 16L * 1024L * 1024L

/** 标准前 16 MiB MD5 摘要缓存键，所有复用该算法的源共享会话级单飞计算结果。 */
public const val PREFIX_MD5_16M_CACHE_KEY: String = "md5:0:16777216"

/** 旁挂文件读取结果（附带真实文件名与命中的后缀，供多格式本地源按后缀分派解析器）。 */
public data class SidecarFile(
    val fileName: String,
    val matchedSuffix: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SidecarFile) return false
        return fileName == other.fileName && matchedSuffix == other.matchedSuffix && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = fileName.hashCode()
        result = 31 * result + matchedSuffix.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

public data class MediaWindowReadResult(
    val bytesRead: Long,
    val totalSizeBytes: Long? = null,
)

public data class MediaFingerprintResult(
    val value: String,
    val totalSizeBytes: Long? = null,
)

/**
 * 有界流式媒体切片读取回调：
 * - `offset >= 0` 表示从文件头偏移读取；`offset < 0` 表示距文件尾倒数（如 OpenSubtitles 尾 64 KiB 哈希）；
 * - 每次回调 `onChunk` 单块 `<= 64 KiB`，零大数组堆分配；
 * - 无法读取时返回 `null`。
 */
public fun interface MediaWindowStreamer {
    public suspend fun stream(
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult?
}

/** 通用流式前 [maxBytes] 字节 MD5 摘要工具（单块增量喂入，零 16 MiB 连续堆分配）。 */
public suspend fun computePrefixMd5(
    streamer: MediaWindowStreamer,
    maxBytes: Long = MEDIA_WINDOW_MAX_BYTES,
): MediaFingerprintResult? {
    val bounded = maxBytes.coerceIn(1L, MEDIA_WINDOW_MAX_BYTES)
    val accumulator = SourceCrypto.md5Accumulator()
    val read = streamer.stream(offset = 0L, maxBytes = bounded) { buffer, length ->
        if (length > 0) accumulator.update(buffer, 0, length)
    } ?: return null
    if (read.bytesRead <= 0L) return null
    val totalSize = read.totalSizeBytes?.takeIf { it > 0L } ?: read.bytesRead
    return MediaFingerprintResult(
        value = accumulator.hexDigest(),
        totalSizeBytes = totalSize,
    )
}
