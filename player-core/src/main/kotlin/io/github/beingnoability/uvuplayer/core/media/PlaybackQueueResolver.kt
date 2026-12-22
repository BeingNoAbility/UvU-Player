package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching

/** 按调用方已经确定的目录顺序创建队列；单个兄弟文件失效只跳过该项，当前项失败仍向上抛出。 */
suspend fun MediaSource.resolvePlayMediaWithQueue(
    current: MediaEntry,
    orderedEntries: List<MediaEntry>,
): PlayableMedia {
    val candidates = orderedEntries.asSequence()
        .filter { !it.isDirectory && isVideoFile(it.name) }
        .distinctBy { it.path }
        .toList()
        .let { entries -> if (entries.any { it.path == current.path }) entries else entries + current }
    val resolved = mutableListOf<PlayableMedia>()
    var currentIndex = -1
    candidates.forEach { entry ->
        val media = if (entry.path == current.path) {
            resolvePlayMedia(entry)
        } else {
            runSuspendCatching { resolvePlayMedia(entry) }.getOrNull() ?: return@forEach
        }
        if (entry.path == current.path) currentIndex = resolved.size
        resolved += media
    }
    check(currentIndex >= 0) { "Current media could not be added to playback queue" }
    return resolved[currentIndex].withPlaybackQueue(resolved, currentIndex)
}
