package io.github.beingnoability.uvuplayer.bangumi.comment

import io.github.beingnoability.uvuplayer.comment.contract.CommentRichText

data class BangumiCommentAuthor(
    val id: Long,
    val username: String,
    val nickname: String,
    val signature: String? = null,
    val avatarUrl: String? = null,
) {
    val displayName: String get() = nickname.ifBlank { username.ifBlank { "Bangumi 用户" } }
}

data class BangumiEpisodeCommentReply(
    val id: Long,
    val author: BangumiCommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val relatedCommentId: Long = 0,
    val replyToAuthorName: String? = null,
)

data class BangumiEpisodeCommentThread(
    val id: Long,
    val author: BangumiCommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val replies: List<BangumiEpisodeCommentReply>,
    val reactionCount: Int,
)

data class BangumiEpisodeRef(
    val id: Long,
    val type: Int,
    val sort: Double,
    val episodeNumber: Double?,
    val title: String,
    val commentCount: Int,
)

sealed interface BangumiEpisodeMapping {
    data class Mapped(val episode: BangumiEpisodeRef) : BangumiEpisodeMapping
    data object InvalidLocalEpisode : BangumiEpisodeMapping
    data object NotFound : BangumiEpisodeMapping
    data object Conflict : BangumiEpisodeMapping
}

private fun Double?.toExactPositiveLong(): Long? =
    this?.takeIf { it.isFinite() && it > 0.0 && it < Long.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toLong()

private fun Double?.matchesExactDouble(target: Double): Boolean =
    this != null && this.isFinite() && kotlin.math.abs(this - target) < 1e-6

/**
 * 集号坐标映射：
 * - 默认 `allowCumulativeSortFallback = false` 严格仅匹配 `ep`（保持原有海报墙/契约测试兼容）；
 * - 特殊集（`isSpecial = true`）严格仅在 `type == 1`（SP）中按 `specialIndex` 匹配，绝不静默回落第 1 话；
 * - `.5` 半集与显式 `0` 话（`allowZero = true`）优先在正片 `type == 0` 匹配，未命中再查 `type == 1`；
 * - 启用三段映射（`allowCumulativeSortFallback = true`）时依次尝试：
 *   1. 精确 `ep` 匹配；
 *   2. 精确累计 `sort` 匹配（如游郭篇 34、芙莉莲 S2 29）；
 *   3. 同目录相对序号归一化 `localEpisodeNumber - siblingMinEpisode + 1`（仅当 `siblingMinEpisode > 1` 且不越界）。
 */
fun mapBangumiEpisode(
    localEpisodeNumber: Long,
    remoteEpisodes: List<BangumiEpisodeRef>,
    bangumiOffset: Long = 0L,
    allowCumulativeSortFallback: Boolean = false,
    siblingMinEpisode: Int? = null,
    allowZero: Boolean = false,
    isSpecial: Boolean = false,
    specialIndex: Int? = null,
    episodeDecimalHint: Double? = null,
): BangumiEpisodeMapping {
    if (isSpecial) {
        val idx = specialIndex?.takeIf { it > 0 }?.toLong() ?: return BangumiEpisodeMapping.NotFound
        val spEpisodes = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val byEp = spEpisodes.filter { it.episodeNumber.toExactPositiveLong() == idx }
        val matches = byEp.ifEmpty { spEpisodes.filter { it.sort.toExactPositiveLong() == idx } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (episodeDecimalHint != null && episodeDecimalHint.isFinite() && episodeDecimalHint > 0.0) {
        val regular = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }
        val sp = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val matches = regular.filter { it.episodeNumber.matchesExactDouble(episodeDecimalHint) || it.sort.matchesExactDouble(episodeDecimalHint) }
            .ifEmpty { sp.filter { it.episodeNumber.matchesExactDouble(episodeDecimalHint) || it.sort.matchesExactDouble(episodeDecimalHint) } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (localEpisodeNumber == 0L && allowZero) {
        val regular = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }
        val sp = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val matches = regular.filter { it.episodeNumber.matchesExactDouble(0.0) || it.sort.matchesExactDouble(0.0) }
            .ifEmpty { sp.filter { it.episodeNumber.matchesExactDouble(0.0) || it.sort.matchesExactDouble(0.0) } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (localEpisodeNumber <= 0) return BangumiEpisodeMapping.InvalidLocalEpisode
    val regularEpisodes = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }

    fun matchesByEp(coordinate: Long): List<BangumiEpisodeRef> = regularEpisodes.filter { episode ->
        episode.episodeNumber.toExactPositiveLong() == coordinate
    }

    fun matchesBySort(coordinate: Long): List<BangumiEpisodeRef> = regularEpisodes.filter { episode ->
        episode.sort.toExactPositiveLong() == coordinate
    }

    var matches = if (bangumiOffset < 0L) {
        val shifted = localEpisodeNumber + bangumiOffset
        if (shifted > 0L) matchesByEp(shifted) else emptyList()
    } else {
        emptyList()
    }
    if (matches.isEmpty()) {
        matches = matchesByEp(localEpisodeNumber)
    }

    if (matches.isEmpty() && allowCumulativeSortFallback) {
        matches = matchesBySort(localEpisodeNumber)
    }

    if (matches.isEmpty() && allowCumulativeSortFallback && siblingMinEpisode != null && siblingMinEpisode > 1) {
        val relative = localEpisodeNumber - siblingMinEpisode.toLong() + 1L
        val maxEp = regularEpisodes.mapNotNull { it.episodeNumber.toExactPositiveLong() }.maxOrNull() ?: 0L
        if (relative in 1L..maxEp) {
            matches = matchesByEp(relative)
        }
    }

    return when (matches.size) {
        0 -> BangumiEpisodeMapping.NotFound
        1 -> BangumiEpisodeMapping.Mapped(matches.single())
        else -> BangumiEpisodeMapping.Conflict
    }
}

private const val BANGUMI_REGULAR_EPISODE_TYPE = 0
private const val BANGUMI_SP_EPISODE_TYPE = 1
