package io.github.beingnoability.uvuplayer.source.dandanplay

import kotlinx.serialization.Serializable

@Serializable
data class DandanplayMatchRequest(
    val fileName: String? = null,
    val fileHash: String,
    val fileSize: Long,
    val matchMode: String,
)

@Serializable
data class DandanplayMatchResponse(
    val isMatched: Boolean = false,
    val matches: List<DandanplayMatch> = emptyList(),
    val errorCode: Int = 0,
    val success: Boolean = true,
    val errorMessage: String? = null,
)

@Serializable
data class DandanplayMatch(
    val episodeId: Long = 0,
    val animeId: Long = 0,
    val animeTitle: String = "",
    val episodeTitle: String = "",
    val type: String? = null,
    val shift: Int = 0,
)

@Serializable
data class DandanplayCommentResponse(
    val count: Int = 0,
    val comments: List<DandanplayComment> = emptyList(),
)

@Serializable
data class DandanplayComment(
    val cid: Long = 0,
    val p: String = "",
    val m: String = "",
)

@Serializable
data class DandanplaySearchEpisodesResponse(
    val success: Boolean = true,
    val animes: List<DandanplayAnime> = emptyList(),
)

@Serializable
data class DandanplayAnime(
    val animeId: Long = 0,
    val animeTitle: String = "",
    val type: String? = null,
    val episodes: List<DandanplayEpisode> = emptyList(),
)

@Serializable
data class DandanplayEpisode(
    val episodeId: Long = 0,
    val episodeTitle: String = "",
    val episodeNumber: String? = null,
    val airDate: String? = null,
)

@Serializable
data class DandanplaySearchAnimeResponse(
    val success: Boolean = true,
    val animes: List<DandanplayAnimeSummary> = emptyList(),
)

@Serializable
data class DandanplayAnimeSummary(
    val animeId: Long = 0,
    val animeTitle: String = "",
    val type: String? = null,
    val typeDescription: String? = null,
    val bangumiId: String? = null,
    val imageUrl: String? = null,
    val startDate: String? = null,
    val episodeCount: Int? = null,
    val rating: Double? = null,
    val intro: String? = null,
)

@Serializable
data class DandanplayBangumiResponse(
    val success: Boolean = true,
    val bangumi: DandanplayBangumi? = null,
)

@Serializable
data class DandanplayBangumi(
    val animeId: Long = 0,
    val animeTitle: String = "",
    val imageUrl: String? = null,
    val bangumiUrl: String? = null,
    val episodes: List<DandanplayEpisode> = emptyList(),
    val relateds: List<DandanplayRelated> = emptyList(),
)

@Serializable
data class DandanplayRelated(
    val animeId: Long = 0,
    val animeTitle: String = "",
    val imageUrl: String? = null,
    val rating: Double? = null,
    val startDate: String? = null,
)
