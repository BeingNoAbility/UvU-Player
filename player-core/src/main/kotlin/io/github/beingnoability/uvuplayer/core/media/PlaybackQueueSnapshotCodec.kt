package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 进程被杀恢复用的中心滑动窗口队列编解码器：
 * - 以 `currentIndex` 为中心向两侧对称扩展，严格控制 UTF-8 序列化体积 `<= maxBytes`（默认 64 KiB），
 *   避免 200+ 集大队列因 Binder 事务超限抛 TransactionTooLargeException，也不会在超限时粗暴塌缩为单集；
 * - 显式剥离 `headers` 凭据头，保留结构化 `metadataBag`（弹幕/Bangumi 归属元数据）。
 */
object PlaybackQueueSnapshotCodec {
    const val MAX_SNAPSHOT_BYTES: Int = 64 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun encode(queue: PlaybackQueue, maxBytes: Int = MAX_SNAPSHOT_BYTES): String? {
        if (maxBytes <= 0 || queue.items.isEmpty() || queue.currentIndex !in queue.items.indices) {
            return null
        }
        val items = queue.items
        val center = queue.currentIndex
        val cachedSnapshots = arrayOfNulls<PlayableMediaSnapshot>(items.size)
        val cachedSizes = IntArray(items.size) { -1 }

        fun snapshotAt(index: Int): PlayableMediaSnapshot {
            return cachedSnapshots[index] ?: items[index].toSnapshot().also { cachedSnapshots[index] = it }
        }

        fun encodedSizeAt(index: Int): Int {
            val cached = cachedSizes[index]
            if (cached >= 0) return cached
            val bytes = json.encodeToString(snapshotAt(index)).toByteArray(Charsets.UTF_8).size
            cachedSizes[index] = bytes
            return bytes
        }

        val envelopeOverhead = json.encodeToString(
            PlaybackQueueSnapshot(currentIndex = items.size, items = emptyList()),
        ).toByteArray(Charsets.UTF_8).size + 8

        var left = center
        var right = center
        var estimatedBytes = envelopeOverhead + encodedSizeAt(center)

        if (estimatedBytes > maxBytes) {
            // 仍用精确序列化核验单集是否确实超出预算（overhead 估算偏保守时放行可容纳单集）
            val single = json.encodeToString(
                PlaybackQueueSnapshot(currentIndex = 0, items = listOf(snapshotAt(center))),
            )
            return single.takeIf { it.toByteArray(Charsets.UTF_8).size <= maxBytes }
        }

        while (true) {
            var expanded = false
            val nextRight = right + 1
            if (nextRight < items.size) {
                val cost = encodedSizeAt(nextRight) + 1 // comma separator
                if (estimatedBytes + cost <= maxBytes) {
                    right = nextRight
                    estimatedBytes += cost
                    expanded = true
                }
            }
            val nextLeft = left - 1
            if (nextLeft >= 0) {
                val cost = encodedSizeAt(nextLeft) + 1 // comma separator
                if (estimatedBytes + cost <= maxBytes) {
                    left = nextLeft
                    estimatedBytes += cost
                    expanded = true
                }
            }
            if (!expanded) break
        }

        // 精确序列化并兜底校验实际 UTF-8 字节长度 <= maxBytes
        while (true) {
            val window = ArrayList<PlayableMediaSnapshot>(right - left + 1)
            for (i in left..right) {
                window.add(snapshotAt(i))
            }
            val encoded = json.encodeToString(
                PlaybackQueueSnapshot(
                    currentIndex = center - left,
                    items = window,
                ),
            )
            if (encoded.toByteArray(Charsets.UTF_8).size <= maxBytes) {
                return encoded
            }
            if (left == center && right == center) {
                return null
            }
            val rightDistance = right - center
            val leftDistance = center - left
            if (rightDistance >= leftDistance && right > center) {
                right--
            } else if (left < center) {
                left++
            } else {
                right--
            }
        }
    }

    fun decode(raw: String?): PlaybackQueue? {
        if (raw.isNullOrBlank()) return null
        val snapshot = runCatching { json.decodeFromString<PlaybackQueueSnapshot>(raw) }.getOrNull() ?: return null
        if (snapshot.items.isEmpty() || snapshot.currentIndex !in snapshot.items.indices) return null
        val items = snapshot.items.map { it.toPlayableMedia() }
        return PlaybackQueue(
            items = items,
            currentIndex = snapshot.currentIndex,
        )
    }

    private fun PlayableMedia.toSnapshot(): PlayableMediaSnapshot = PlayableMediaSnapshot(
        url = url,
        title = title,
        sourceKind = sourceKind.name,
        providerId = providerId,
        contentUri = contentUri,
        mediaKey = mediaKey,
        fileSizeBytes = fileSizeBytes,
        metadataBag = metadataBag?.let { bag ->
            PlaybackMetadataBagSnapshot(
                tmdbId = bag.tmdbId,
                bangumiSubjectId = bag.bangumiSubjectId,
                seriesTitle = bag.seriesTitle,
                episodeNumber = bag.episodeNumber,
                episodeOffset = bag.episodeOffset,
                sourceProviderId = bag.sourceProviderId,
            )
        },
    )

    private fun PlayableMediaSnapshot.toPlayableMedia(): PlayableMedia {
        val parsedKind = runCatching { MediaSourceKind.valueOf(sourceKind) }.getOrDefault(MediaSourceKind.EXTERNAL)
        return PlayableMedia(
            url = url,
            headers = emptyMap(),
            title = title,
            sourceKind = parsedKind,
            providerId = providerId.ifBlank { parsedKind.name },
            contentUri = contentUri,
            mediaKey = mediaKey,
            fileSizeBytes = fileSizeBytes,
            metadataBag = metadataBag?.let { bag ->
                PlaybackMetadataBag(
                    tmdbId = bag.tmdbId,
                    bangumiSubjectId = bag.bangumiSubjectId,
                    seriesTitle = bag.seriesTitle,
                    episodeNumber = bag.episodeNumber,
                    episodeOffset = bag.episodeOffset,
                    sourceProviderId = bag.sourceProviderId,
                )
            },
            playbackQueue = null,
        )
    }

    @Serializable
    private data class PlaybackMetadataBagSnapshot(
        val tmdbId: Long? = null,
        val bangumiSubjectId: Long? = null,
        val seriesTitle: String? = null,
        val episodeNumber: Int? = null,
        val episodeOffset: Int? = null,
        val sourceProviderId: String? = null,
    )

    @Serializable
    private data class PlayableMediaSnapshot(
        val url: String,
        val title: String,
        val sourceKind: String,
        val providerId: String,
        val contentUri: String? = null,
        val mediaKey: String? = null,
        val fileSizeBytes: Long? = null,
        val metadataBag: PlaybackMetadataBagSnapshot? = null,
    )

    @Serializable
    private data class PlaybackQueueSnapshot(
        val currentIndex: Int,
        val items: List<PlayableMediaSnapshot>,
    )
}
