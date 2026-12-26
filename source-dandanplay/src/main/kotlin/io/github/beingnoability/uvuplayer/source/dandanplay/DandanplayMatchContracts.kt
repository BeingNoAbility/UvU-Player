package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching

enum class DandanplayMatchMethod {
    BANGUMI_DATABASE,
    TMDB_DATABASE,
    TMDB_PATH,
    HASH,
    FILENAME_SEARCH,
    MANUAL,
    NONE,
    ;

    fun toOriginKind(): MatchOriginKind = when (this) {
        BANGUMI_DATABASE, TMDB_DATABASE, TMDB_PATH -> MatchOriginKind.EXTERNAL_ID
        HASH -> MatchOriginKind.FINGERPRINT
        FILENAME_SEARCH -> MatchOriginKind.METADATA_SEARCH
        MANUAL -> MatchOriginKind.MANUAL
        NONE -> MatchOriginKind.NONE
    }
}

data class DandanplayMatchResult(
    val episodeId: Long,
    val animeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    val shift: Int = 0,
    val matchMethod: DandanplayMatchMethod = DandanplayMatchMethod.NONE,
    val ambiguous: Boolean = false,
    val candidateAnimes: List<DandanplayAnimeSummary> = emptyList(),
)

data class DandanplayMatchConfig(
    val tmdbIdMatchPattern: String,
    val matchOrder: List<DandanplayMatchMethod>,
)

data class DandanplayMatchQuery(
    val fileName: String,
    val urlOrPath: String = "",
    val config: DandanplayMatchConfig = DandanplayMatchConfig("", emptyList()),
    val hashProvider: (suspend () -> Pair<Long, String>?)? = null,
    val databaseTmdbId: Long? = null,
    val seasonHint: Int? = null,
    val episodeHint: Int? = null,
    val episodeOrdinalHint: Int? = null,
    val bangumiEpisodeOffset: Long = 0L,
    val preferHash: Boolean = false,
    val databaseBangumiSubjectId: Long? = null,
    val seriesTitleHint: String? = null,
    val signals: MediaIdentitySignals? = null,
)

data class EpisodeLocateContext(
    val fileName: String,
    val episodeHint: Int? = null,
    val episodeOrdinalHint: Int? = null,
    val bangumiEpisodeOffset: Long = 0L,
    val allowReverseOffset: Boolean = false,
    val allowFileNameFallback: Boolean = true,
    val siblingMinEpisode: Int? = null,
    val isSpecial: Boolean = false,
    val specialIndex: Int? = null,
    val episodeDecimalHint: Double? = null,
    val strictOffset: Boolean = false,
)

data class AnimeSearchSelection(
    val anime: DandanplayAnimeSummary,
    val ambiguous: Boolean,
    val candidateAnimes: List<DandanplayAnimeSummary> = listOf(anime),
)

fun parseDandanplayMatchOrder(names: List<String>): List<DandanplayMatchMethod> =
    names.mapNotNull { name -> runCatching { DandanplayMatchMethod.valueOf(name) }.getOrNull() }

class DandanplayCommentFetcher(private val api: DandanplayApi) {
    suspend fun match(
        fileName: String,
        fileHash: String,
        fileSize: Long,
        signals: MediaIdentitySignals? = null,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        val resp = api.match(fileName, fileHash, fileSize)
        if (resp.isMatched) {
            return@runSourceCatching resp.matches.firstOrNull()?.let {
                DandanplayMatchResult(
                    episodeId = it.episodeId,
                    animeId = it.animeId,
                    animeTitle = it.animeTitle,
                    episodeTitle = it.episodeTitle,
                    shift = it.shift,
                    matchMethod = DandanplayMatchMethod.HASH,
                )
            }
        }
        if (resp.matches.isEmpty()) return@runSourceCatching null
        val chosen = DandanplayEpisodeLocator.disambiguateDandanMatches(
            matches = resp.matches,
            fileName = fileName,
            signals = signals,
            seasonHint = seasonHint,
            episodeHint = episodeHint,
        ) ?: return@runSourceCatching null
        DandanplayMatchResult(
            episodeId = chosen.episodeId,
            animeId = chosen.animeId,
            animeTitle = chosen.animeTitle,
            episodeTitle = chosen.episodeTitle,
            shift = chosen.shift,
            matchMethod = DandanplayMatchMethod.FILENAME_SEARCH,
        )
    }.getOrNull()

    suspend fun fetchOrThrow(episodeId: Long): List<DanmakuItem> {
        val resp = try {
            api.comment(episodeId, withRelated = true)
        } catch (_: DandanplayResponseTooLargeException) {
            api.comment(episodeId, withRelated = false)
        }
        return resp.comments.mapNotNull { parseComment(it) }.sortedBy { it.timeSec }
    }

    private fun parseComment(c: DandanplayComment): DanmakuItem? {
        val p = c.p.split(",")
        if (p.size < 3) return null
        val time = p[0].toDoubleOrNull() ?: return null
        val mode = DanmakuMode.fromCode(p[1].toIntOrNull() ?: 1)
        val color = p[2].toIntOrNull() ?: 16777215
        return DanmakuItem(
            timeSec = time,
            mode = mode,
            colorRgb = color,
            text = c.m,
            sourceId = DANDANPLAY_SOURCE_ID,
            fontSize = null,
        )
    }
}
