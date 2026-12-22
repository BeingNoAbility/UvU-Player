package io.github.beingnoability.uvuplayer.extension

import android.content.Context
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.StreamingPrefixHasher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 零 OOM 流式媒体窗口提供者：
 * 统一通过 [MediaSourceRegistry] 委托给对应 `providerId` 的媒体源实现，
 * 供扩展按需流式计算任意偏移窗口的摘要（MD5 / OpenSubtitles 尾 64 KiB 等），零 16 MiB 连续堆分配。
 */
class StreamPrefixHashProvider(
    private val context: Context? = null,
    private val registry: MediaSourceRegistryStore? = null,
) {
    suspend fun streamMediaWindow(
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        val bounded = maxBytes.coerceAtMost(MEDIA_WINDOW_MAX_BYTES)
        if (bounded <= 0L) return@withContext null
        try {
            val provider = if (registry != null) {
                registry.find(media.providerId)
            } else {
                MediaSourceRegistry.find(media.providerId)
            } ?: return@withContext null
            provider.streamMediaWindow(context, media, offset, bounded, onChunk)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    internal companion object {
        const val STREAM_BUFFER_BYTES = StreamingPrefixHasher.STREAM_BUFFER_BYTES

        fun parseContentRangeTotal(contentRange: String?): Long? =
            StreamingPrefixHasher.parseContentRangeTotal(contentRange)
    }
}
