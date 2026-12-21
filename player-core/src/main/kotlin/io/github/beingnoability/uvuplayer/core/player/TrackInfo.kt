package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.core.text.SafeRegex

/** 轨道列表(视频/音频/字幕)。track-list/count 变化时重建。 */
data class TrackList(
    val video: List<TrackInfo> = emptyList(),
    val audio: List<TrackInfo> = emptyList(),
    val subtitle: List<TrackInfo> = emptyList(),
)

data class TrackInfo(
    val id: Int,
    val type: TrackType,
    val title: String? = null,
    val lang: String? = null,
    val codec: String? = null,
    val external: Boolean = false,
    val selected: Boolean = false,
)

enum class TrackType { VIDEO, AUDIO, SUBTITLE }

private const val MAX_TRACK_PATTERN_LENGTH = 256

/** 按用户配置的轨道正则（超长或非法正则时安全降级为忽略大小写字面包含）匹配轨道标题或语言。 */
fun TrackInfo.matchesTrackPattern(pattern: String): Boolean {
    val searchable = buildString {
        title?.let { append(it); append(' ') }
        lang?.let(::append)
    }
    if (pattern.length > MAX_TRACK_PATTERN_LENGTH) {
        return searchable.contains(pattern, ignoreCase = true)
    }
    val regex = runCatching { SafeRegex(pattern, ignoreCase = true) }.getOrNull()
    return if (regex != null) {
        regex.find(searchable) != null
    } else {
        searchable.contains(pattern, ignoreCase = true)
    }
}
