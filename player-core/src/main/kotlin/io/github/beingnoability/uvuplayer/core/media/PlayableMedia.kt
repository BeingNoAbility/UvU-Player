package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag

/**
 * 单次播放器会话内的有界选集队列。队列只在应用进程内传递，不进入 Intent/SavedState。
 */
data class PlaybackQueue(
    val items: List<PlayableMedia>,
    val currentIndex: Int,
) {
    init {
        require(items.isNotEmpty()) { "播放队列不能为空" }
        require(currentIndex in items.indices) { "当前播放索引越界" }
    }
}

/**
 * 可播放媒体。播放器核心只关注定位、认证头、重定向策略与文件队列，不携带刮削或插件业务字段。
 */
data class PlayableMedia(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val title: String,
    val sourceKind: MediaSourceKind,
    val providerId: String = sourceKind.name,
    val contentUri: String? = null,
    val mediaKey: String? = null,
    val fileSizeBytes: Long? = null,
    val metadataBag: PlaybackMetadataBag? = null,
    val playbackQueue: PlaybackQueue? = null,
) {
    override fun toString(): String =
        "PlayableMedia(url=<redacted>, headers=<redacted>, title=$title, sourceKind=$sourceKind, " +
            "providerId=$providerId, contentUri=${if (contentUri == null) "null" else "<redacted>"}, mediaKey=$mediaKey, " +
            "fileSizeBytes=$fileSizeBytes, hasMetadataBag=${metadataBag?.hasStructuredIdentifiers == true}, " +
            "queueSize=${playbackQueue?.items?.size ?: 0})"
}

fun PlayableMedia.withPlaybackQueue(
    orderedMedia: List<PlayableMedia>,
    currentIndex: Int,
    maxItems: Int = 500,
): PlayableMedia {
    require(maxItems > 0) { "播放队列上限必须为正数" }
    require(currentIndex in orderedMedia.indices) { "当前媒体不在播放队列内" }
    val windowStart = (currentIndex - maxItems / 2)
        .coerceAtLeast(0)
        .coerceAtMost((orderedMedia.size - maxItems).coerceAtLeast(0))
    val bounded = orderedMedia.drop(windowStart).take(maxItems).map { item ->
        item.copy(headers = emptyMap(), playbackQueue = null)
    }
    return copy(
        playbackQueue = PlaybackQueue(
            items = bounded,
            currentIndex = currentIndex - windowStart,
        ),
    )
}
