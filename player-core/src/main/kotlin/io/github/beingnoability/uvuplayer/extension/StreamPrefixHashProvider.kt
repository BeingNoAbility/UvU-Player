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
 * 零 OOM 流式前缀哈希提供者：
 * 统一通过 [MediaSourceRegistry] 委托给对应 `providerId` 的媒体源实现，
 * 消除核心层对具体 WebDAV / SMB 仓库的硬编码分支。
 */
class StreamPrefixHashProvider(
    private val context: Context? = null,
    private val registry: MediaSourceRegistryStore? = null,
) {
    suspend fun computePrefixMd5AndSize(
        media: PlayableMedia,
        maxBytes: Long = PREFIX_HASH_MAX_BYTES,
    ): MediaPrefixHashResult? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        try {
            val provider = if (registry != null) {
                registry.find(media.providerId)
            } else {
                MediaSourceRegistry.find(media.providerId)
            } ?: return@withContext null
            provider.computePrefixMd5AndSize(context, media, maxBytes)?.let { hash ->
                MediaPrefixHashResult(sizeBytes = hash.sizeBytes, prefixMd5Hex = hash.prefixMd5Hex)
            }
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
