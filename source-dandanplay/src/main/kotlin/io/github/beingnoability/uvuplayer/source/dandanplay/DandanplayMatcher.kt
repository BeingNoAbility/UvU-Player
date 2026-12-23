package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.SafeRegex
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching
import kotlin.math.abs
import kotlin.math.roundToInt

enum class DandanplayMatchMethod {
    BANGUMI_DATABASE,
    TMDB_DATABASE,
    TMDB_PATH,
    TMDB_QUICK,
    HASH,
    DANDANPLAY_DATABASE,
    FILENAME_SEARCH,
    MANUAL,
    NONE,
    ;

    fun toOriginKind(): MatchOriginKind = when (this) {
        BANGUMI_DATABASE, TMDB_DATABASE, TMDB_PATH, TMDB_QUICK -> MatchOriginKind.EXTERNAL_ID
        HASH -> MatchOriginKind.FINGERPRINT
        DANDANPLAY_DATABASE -> MatchOriginKind.FOLDER_CACHE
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
        val chosen = DandanplayMatcher.disambiguateDandanMatches(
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
        val resp = api.comment(episodeId, withRelated = true)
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

data class DandanplayMatchConfig(
    val tmdbIdMatchPattern: String,
    val matchOrder: List<DandanplayMatchMethod>,
)

fun parseDandanplayMatchOrder(names: List<String>): List<DandanplayMatchMethod> =
    names.mapNotNull { name -> runCatching { DandanplayMatchMethod.valueOf(name) }.getOrNull() }

/** 脱离 scraped/library 耦合的偏移忽略集判断：正漂移的前 bangumiOffset 集为先行篇/第 0 话。 */
fun isOffsetIgnoredEpisode(bangumiOffset: Long, localEpisodeNumber: Long): Boolean =
    bangumiOffset > 0L && localEpisodeNumber in 1L..bangumiOffset

fun shiftedDanmakuEpisodeNumber(episodeNumber: Int, bangumiOffset: Long): Int? {
    if (bangumiOffset <= 0L) return episodeNumber
    if (isOffsetIgnoredEpisode(bangumiOffset, episodeNumber.toLong())) {
        return null
    }
    return (episodeNumber - bangumiOffset.toInt()).takeIf { it > 0 }
}

class DandanplayMatcher(
    private val api: DandanplayApi,
    private val sourceProvider: DandanplayCommentFetcher = DandanplayCommentFetcher(api),
) {
    suspend fun match(
        fileName: String,
        urlOrPath: String,
        config: DandanplayMatchConfig,
        hashProvider: (suspend () -> Pair<Long, String>?)? = null,
        databaseTmdbId: Long? = null,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        preferHash: Boolean = false,
        databaseBangumiSubjectId: Long? = null,
        seriesTitleHint: String? = null,
        signals: MediaIdentitySignals? = null,
    ): DandanplayMatchResult? {
        matchByPriority(
            fileName = fileName,
            urlOrPath = urlOrPath,
            config = config,
            hashProvider = hashProvider,
            databaseTmdbId = databaseTmdbId,
            seasonHint = seasonHint,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            preferHash = preferHash,
            databaseBangumiSubjectId = databaseBangumiSubjectId,
            seriesTitleHint = seriesTitleHint,
            signals = signals,
        )?.let { return it }

        if (preferHash) return null
        return matchByFileName(
            fileName = fileName,
            seasonHint = seasonHint,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            seriesTitleHint = seriesTitleHint,
            signals = signals,
        )
    }

    suspend fun matchByPriority(
        fileName: String,
        urlOrPath: String,
        config: DandanplayMatchConfig,
        hashProvider: (suspend () -> Pair<Long, String>?)? = null,
        databaseTmdbId: Long? = null,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        preferHash: Boolean = false,
        databaseBangumiSubjectId: Long? = null,
        seriesTitleHint: String? = null,
        signals: MediaIdentitySignals? = null,
    ): DandanplayMatchResult? {
        val season = seasonHint ?: signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(fileName)
        val effEp = episodeHint ?: signals?.episodeHint
        val isSpecial = signals?.isSpecial == true
        val specialIndex = signals?.specialIndex
        val epDecimal = signals?.episodeDecimalHint
        if (preferHash) {
            return hashProvider?.let { provider ->
                provider()?.let { (size, hash) ->
                    sourceProvider.match(fileName, hash, size, signals, season, effEp)
                }
            }
        }
        for (method in config.matchOrder) {
            when (method) {
                DandanplayMatchMethod.BANGUMI_DATABASE -> {
                    databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                        matchByBangumiSubject(
                            subjectId = subjectId,
                            fileName = fileName,
                            seriesTitleHint = seriesTitleHint,
                            season = season,
                            episodeHint = effEp,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                            isSpecial = isSpecial,
                            specialIndex = specialIndex,
                            episodeDecimalHint = epDecimal,
                        )?.let { return it }
                    }
                }
                DandanplayMatchMethod.TMDB_DATABASE -> {
                    databaseTmdbId?.takeIf { it > 0L }?.let { tmdbId ->
                        matchByTmdb(
                            tmdbId = tmdbId,
                            fileName = fileName,
                            season = season,
                            episodeHint = effEp,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                            matchMethod = DandanplayMatchMethod.TMDB_DATABASE,
                            isSpecial = isSpecial,
                            specialIndex = specialIndex,
                            episodeDecimalHint = epDecimal,
                        )?.let { return it }
                    }
                    if (DandanplayMatchMethod.BANGUMI_DATABASE !in config.matchOrder) {
                        databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                            matchByBangumiSubject(
                                subjectId = subjectId,
                                fileName = fileName,
                                seriesTitleHint = seriesTitleHint,
                                season = season,
                                episodeHint = effEp,
                                episodeOrdinalHint = episodeOrdinalHint,
                                bangumiEpisodeOffset = bangumiEpisodeOffset,
                                isSpecial = isSpecial,
                                specialIndex = specialIndex,
                                episodeDecimalHint = epDecimal,
                            )?.let { return it }
                        }
                    }
                }
                DandanplayMatchMethod.TMDB_PATH -> {
                    val pathTmdbId = extractTmdbId(urlOrPath, config.tmdbIdMatchPattern)
                    val databaseWillTry = DandanplayMatchMethod.TMDB_DATABASE in config.matchOrder
                    if (pathTmdbId != null && (pathTmdbId != databaseTmdbId || !databaseWillTry)) {
                        matchByTmdb(
                            tmdbId = pathTmdbId,
                            fileName = fileName,
                            season = season,
                            episodeHint = effEp,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                            matchMethod = DandanplayMatchMethod.TMDB_PATH,
                            isSpecial = isSpecial,
                            specialIndex = specialIndex,
                            episodeDecimalHint = epDecimal,
                        )?.let { return it }
                    }
                }
                DandanplayMatchMethod.HASH -> {
                    if (hashProvider != null) {
                        hashProvider()?.let { (size, hash) ->
                            sourceProvider.match(fileName, hash, size, signals, season, effEp)?.let { return it }
                        }
                    }
                }
                else -> Unit
            }
        }
        return null
    }

    suspend fun matchByTmdb(
        tmdbId: Long,
        fileName: String,
        season: Int?,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        matchMethod: DandanplayMatchMethod = DandanplayMatchMethod.TMDB_QUICK,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        val search = api.searchEpisodesByTmdb(tmdbId)
        val anime = selectAnimeForSeason(search.animes, season)
        val hasSeriesOffset = bangumiEpisodeOffset != 0L
        val located = anime?.let {
            locateEpisode(
                animeId = it.animeId,
                fileName = fileName,
                episodeHint = episodeHint,
                episodeOrdinalHint = episodeOrdinalHint,
                bangumiEpisodeOffset = bangumiEpisodeOffset,
                allowFileNameFallback = !hasSeriesOffset,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )?.let { ep -> it to ep }
        } ?: locateEpisodeInSeriesCoveringCandidate(
            animes = search.animes,
            excludedAnimeId = anime?.animeId,
            episodeHint = episodeHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
        )?.let { candidate ->
            locateEpisode(
                animeId = candidate.animeId,
                fileName = fileName,
                episodeHint = episodeHint,
                bangumiEpisodeOffset = bangumiEpisodeOffset,
                allowReverseOffset = true,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )?.let { ep -> candidate to ep }
        }
        val target = located ?: return@runSourceCatching null
        DandanplayMatchResult(
            episodeId = target.second.episodeId,
            animeId = target.first.animeId,
            animeTitle = target.first.animeTitle,
            episodeTitle = target.second.episodeTitle,
            shift = 0,
            matchMethod = matchMethod,
        )
    }.getOrNull()

    private suspend fun locateEpisodeInSeriesCoveringCandidate(
        animes: List<DandanplayAnime>,
        excludedAnimeId: Long?,
        episodeHint: Int?,
        bangumiEpisodeOffset: Long,
    ): DandanplayAnime? {
        if (episodeHint == null || bangumiEpisodeOffset == 0L) return null
        val offset = bangumiEpisodeOffset.toInt()
        val probes = listOf(episodeHint, episodeHint - offset, episodeHint + offset)
            .filter { it > 0 }
            .distinct()
        if (probes.isEmpty()) return null
        val coveringByProbe = mutableMapOf<Int, DandanplayAnime>()
        val coveringCountByProbe = mutableMapOf<Int, Int>()
        for (candidate in animes) {
            if (candidate.animeId <= 0L || candidate.animeId == excludedAnimeId) continue
            val episodes = runSourceCatching { api.bangumi(candidate.animeId).bangumi?.episodes }
                .getOrNull() ?: continue
            val numbers = episodes.mapNotNull { it.episodeNumber?.toIntOrNull()?.takeIf { n -> n > 0 } }.toSet()
            if (numbers.isEmpty()) continue
            probes.forEach { probe ->
                if (probe in numbers) {
                    if (coveringByProbe.putIfAbsent(probe, candidate) != null) {
                        coveringCountByProbe[probe] = (coveringCountByProbe[probe] ?: 1) + 1
                    }
                }
            }
        }
        val uniqueHits = probes.mapNotNull { probe ->
            if ((coveringCountByProbe[probe] ?: 1) == 1) coveringByProbe[probe] else null
        }
        val distinct = uniqueHits.distinctBy { it.animeId }
        return distinct.singleOrNull()
    }

    suspend fun resolveAnimeIdByBangumiSubject(
        subjectId: Long,
        keywords: List<String>,
        seasonHint: Int? = null,
    ): Long? = runSourceCatching {
        if (subjectId <= 0L) return@runSourceCatching null
        val candidates = linkedMapOf<Long, DandanplayAnimeSummary>()
        keywords.asSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_BANGUMI_SEARCH_KEYWORDS)
            .forEach { keyword ->
                api.searchAnime(keyword).animes
                    .asSequence()
                    .filter { it.animeId > 0L }
                    .forEach { anime -> candidates.putIfAbsent(anime.animeId, anime) }
            }
        if (candidates.isEmpty()) return@runSourceCatching null
        val bridged = candidates.values.filter { it.bangumiId?.toLongOrNull() == subjectId }
        if (bridged.size == 1) return@runSourceCatching bridged.single().animeId
        val forArbitration = candidates.values.map { anime ->
            DandanplayAnime(animeId = anime.animeId, animeTitle = anime.animeTitle, type = anime.type)
        }
        selectAnimeForSeason(forArbitration, seasonHint)?.animeId
    }.getOrNull()

    suspend fun matchByBangumiSubject(
        subjectId: Long,
        fileName: String,
        seriesTitleHint: String? = null,
        season: Int? = null,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        if (subjectId <= 0L) return@runSourceCatching null
        val titleKeywords = seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            listOfNotNull(
                raw,
                cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw },
            )
        }.orEmpty()
        val keywords = titleKeywords.ifEmpty {
            listOfNotNull(cleanSearchKeyword(fileName).takeIf { it.isNotBlank() })
        }
        if (keywords.isEmpty()) return@runSourceCatching null
        val animeId = resolveAnimeIdByBangumiSubject(
            subjectId = subjectId,
            keywords = keywords,
            seasonHint = season,
        ) ?: return@runSourceCatching null
        matchByAnimeId(
            animeId = animeId,
            fileName = fileName,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            matchMethod = DandanplayMatchMethod.BANGUMI_DATABASE,
            isSpecial = isSpecial,
            specialIndex = specialIndex,
            episodeDecimalHint = episodeDecimalHint,
        )
    }.getOrNull()

    suspend fun matchByAnimeId(
        animeId: Long,
        fileName: String,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        matchMethod: DandanplayMatchMethod = DandanplayMatchMethod.DANDANPLAY_DATABASE,
        siblingMinEpisode: Int? = null,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        if (animeId <= 0L) return@runSourceCatching null
        val bangumi = api.bangumi(animeId).bangumi ?: return@runSourceCatching null
        if (bangumi.animeId > 0L && bangumi.animeId != animeId) return@runSourceCatching null
        val episode = locateEpisode(
            episodes = bangumi.episodes,
            fileName = fileName,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            allowFileNameFallback = bangumiEpisodeOffset == 0L,
            siblingMinEpisode = siblingMinEpisode,
            isSpecial = isSpecial,
            specialIndex = specialIndex,
            episodeDecimalHint = episodeDecimalHint,
        ) ?: return@runSourceCatching null
        DandanplayMatchResult(
            episodeId = episode.episodeId,
            animeId = animeId,
            animeTitle = bangumi.animeTitle,
            episodeTitle = episode.episodeTitle,
            shift = 0,
            matchMethod = matchMethod,
        )
    }.getOrNull()

    suspend fun matchByFileName(
        fileName: String,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        seriesTitleHint: String? = null,
        signals: MediaIdentitySignals? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        val keywords = buildList {
            seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
                add(raw)
                cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw }?.let(::add)
            }
            signals?.queryCandidates?.forEach(::add)
            cleanSearchKeyword(fileName).takeIf { it.isNotBlank() }?.let(::add)
        }.map(String::trim)
            .filter { it.isNotEmpty() && !isNoiseFileNameQuery(it) }
            .distinct()
            .take(4)
        if (keywords.isEmpty()) return@runSourceCatching null
        val effectiveSeason = seasonHint ?: signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(fileName)
        val effectiveEpisode = episodeHint ?: signals?.episodeHint
        val siblingMinEp = signals?.siblingMinEpisode
        val isSpecial = signals?.isSpecial == true
        val specialIndex = signals?.specialIndex
        val epDecimal = signals?.episodeDecimalHint
        var fallbackCandidates: List<DandanplayAnimeSummary> = emptyList()
        for (keyword in keywords) {
            val search = api.searchAnime(keyword)
            val selection = selectAnimeForFileNameSearchDetailed(
                animes = search.animes,
                seasonHint = effectiveSeason,
                arcSubtitle = signals?.arcSubtitle,
                mediaFormHint = signals?.mediaFormHint ?: MediaFormHint.UNKNOWN,
                queryTitle = keyword,
                partHint = signals?.partHint,
            ) ?: continue
            if (fallbackCandidates.isEmpty() && selection.candidateAnimes.isNotEmpty()) {
                fallbackCandidates = selection.candidateAnimes
            }
            // 低置信/歧义关键词不提前短路，也不发无用 api.bangumi 请求，继续尝试后续候选关键词
            if (selection.ambiguous) {
                continue
            }
            val anime = selection.anime
            val ep = locateEpisode(
                animeId = anime.animeId,
                fileName = fileName,
                episodeHint = effectiveEpisode,
                episodeOrdinalHint = episodeOrdinalHint,
                bangumiEpisodeOffset = bangumiEpisodeOffset,
                siblingMinEpisode = siblingMinEp,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = epDecimal,
            ) ?: continue
            return@runSourceCatching DandanplayMatchResult(
                episodeId = ep.episodeId,
                animeId = anime.animeId,
                animeTitle = anime.animeTitle,
                episodeTitle = ep.episodeTitle,
                shift = 0,
                matchMethod = DandanplayMatchMethod.FILENAME_SEARCH,
                ambiguous = false,
                candidateAnimes = selection.candidateAnimes,
            )
        }
        if (fallbackCandidates.isNotEmpty()) {
            val first = fallbackCandidates.first()
            return@runSourceCatching DandanplayMatchResult(
                episodeId = 0L,
                animeId = first.animeId,
                animeTitle = first.animeTitle,
                episodeTitle = "",
                shift = 0,
                matchMethod = DandanplayMatchMethod.FILENAME_SEARCH,
                ambiguous = true,
                candidateAnimes = fallbackCandidates,
            )
        }
        null
    }.getOrNull()

    private suspend fun locateEpisode(
        animeId: Long,
        fileName: String,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        allowReverseOffset: Boolean = false,
        allowFileNameFallback: Boolean = true,
        siblingMinEpisode: Int? = null,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
    ): DandanplayEpisode? {
        val bangumi = api.bangumi(animeId)
        val episodes = bangumi.bangumi?.episodes ?: return null
        return locateEpisode(
            episodes = episodes,
            fileName = fileName,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            allowReverseOffset = allowReverseOffset,
            allowFileNameFallback = allowFileNameFallback,
            siblingMinEpisode = siblingMinEpisode,
            isSpecial = isSpecial,
            specialIndex = specialIndex,
            episodeDecimalHint = episodeDecimalHint,
        )
    }

    fun locateEpisode(
        episodes: List<DandanplayEpisode>,
        fileName: String,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        allowReverseOffset: Boolean = false,
        allowFileNameFallback: Boolean = true,
        siblingMinEpisode: Int? = null,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
        strictOffset: Boolean = false,
    ): DandanplayEpisode? {
        val fileSpecial = if (isSpecial) null else EpisodeNumberExtractor.extractSpecialInfo(fileName)
        val effectiveSpecial = isSpecial || (episodeHint == null && episodeDecimalHint == null && fileSpecial != null)
        val effectiveSpecialIdx = specialIndex ?: fileSpecial?.index
        if (effectiveSpecial) {
            val idx = effectiveSpecialIdx?.takeIf { it > 0 } ?: return null
            return locateSpecialEpisode(episodes, idx)
        }

        val effectiveDecimal = episodeDecimalHint
            ?: if (episodeHint == null) EpisodeNumberExtractor.extractFractionalEpisode(fileName) else null
        if (effectiveDecimal != null) {
            return episodes.firstOrNull { ep ->
                ep.episodeNumber?.trim()?.toDoubleOrNull()?.let { abs(it - effectiveDecimal) < 1e-6 } == true
            }
        }

        if (episodeHint == 0) {
            return episodes.firstOrNull { ep ->
                ep.episodeNumber?.trim()?.toIntOrNull() == 0
            }
        }

        // 显式偏移（含目录绑定偏移）必须先于未偏移 episodeHint 评估，避免局部集号短路命中错集
        val offset = bangumiEpisodeOffset.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        if (offset != null && offset != 0) {
            if (episodeHint != null) {
                val seriesNumber = episodeHint - offset
                if (seriesNumber > 0) {
                    episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == seriesNumber }?.let { return it }
                }
            }
            // 目录绑定严格偏移模式：越界或缺失时返回 null 交由正常匹配，绝不静默回退到未偏移集号
            if (strictOffset) return null
        }
        if (episodeHint != null) {
            episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == episodeHint }?.let { return it }
        }
        if (episodeOrdinalHint != null) {
            locateEpisodeByOrdinal(episodes, episodeOrdinalHint)?.let { return it }
        }
        if (offset != null && offset != 0 && episodeHint != null && allowReverseOffset) {
            (episodeHint + offset).takeIf { it > 0 }?.let { withinNumber ->
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == withinNumber }?.let { return it }
            }
        }
        // 同目录相对集号归一化（如 27..37 映射 1..11）
        if (episodeHint != null && siblingMinEpisode != null && siblingMinEpisode > 1) {
            val relative = episodeHint - siblingMinEpisode + 1
            if (relative > 0) {
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == relative }?.let { return it }
            }
        }
        if (allowFileNameFallback) {
            val epNum = EpisodeNumberExtractor.extractEpisode(fileName)
            if (epNum != null) {
                if (epNum == 0) {
                    return episodes.firstOrNull { it.episodeNumber?.trim()?.toIntOrNull() == 0 }
                }
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == epNum }?.let { return it }
                if (siblingMinEpisode != null && siblingMinEpisode > 1) {
                    val relative = epNum - siblingMinEpisode + 1
                    if (relative > 0) {
                        episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == relative }?.let { return it }
                    }
                }
            }
            // 剧场版单集兜底：当番剧仅有 1 集（或仅 1 集正片 + 若干 S1/SP 特典）且未提取到集号时直接命中该唯一正片
            if (episodeHint == null && epNum == null) {
                if (episodes.size == 1) return episodes.single()
                val numbered = episodes.filter { it.episodeNumber?.trim()?.toIntOrNull()?.let { n -> n > 0 } == true }
                if (numbered.size == 1) return numbered.single()
            }
        }
        return null
    }

    private fun locateSpecialEpisode(episodes: List<DandanplayEpisode>, index: Int): DandanplayEpisode? {
        val pattern = Regex("(?i)^(?:S|SP|OVA|OAD)0*$index$")
        return episodes.firstOrNull { ep ->
            val raw = ep.episodeNumber?.trim().orEmpty()
            raw.isNotEmpty() && pattern.matches(raw)
        }
    }

    private fun locateEpisodeByOrdinal(episodes: List<DandanplayEpisode>, ordinal: Int): DandanplayEpisode? {
        if (ordinal <= 0) return null
        val numbered = episodes.mapNotNull { episode ->
            episode.episodeNumber?.toIntOrNull()?.takeIf { it > 0 }?.let { it to episode }
        }.sortedBy { it.first }
        if (numbered.zipWithNext().any { (first, second) ->
                second.first.toLong() != first.first.toLong() + 1L
            }
        ) {
            return null
        }
        return numbered.getOrNull(ordinal - 1)?.second
    }

    fun extractTmdbId(urlOrPath: String, pattern: String): Long? = runCatching {
        if (pattern.length > TMDB_PATTERN_MAX_LENGTH) return@runCatching null
        val regex = SafeRegex(pattern)
        val match = regex.find(urlOrPath.take(TMDB_INPUT_MAX_LENGTH)) ?: return@runCatching null
        match.groupValues.drop(1).lastOrNull { it.isNotEmpty() }?.toLongOrNull()
    }.getOrNull()

    companion object {
        const val TMDB_PATTERN_MAX_LENGTH = 64
        private const val TMDB_INPUT_MAX_LENGTH = 256
        private const val MAX_BANGUMI_SEARCH_KEYWORDS = 3

        data class AnimeSearchSelection(
            val anime: DandanplayAnimeSummary,
            val ambiguous: Boolean,
            val candidateAnimes: List<DandanplayAnimeSummary> = listOf(anime),
        )

        private val NOISE_QUERY_REGEX = Regex(
            "(?i)^(?:img|vid|dsc|pxl|mov|mvi|rec|mvimg|wx_camera|screen[_\\s-]?record(?:ing)?|camera|video|movie|clip|demo|test|sample)[_\\s\\-0-9]*$|^\\d{4,}$",
        )

        internal fun isNoiseFileNameQuery(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return true
            if (NOISE_QUERY_REGEX.matches(trimmed)) return true
            val norm = MediaIdentityParser.normalizeForMatch(trimmed)
            return norm.isEmpty() || norm.all { it.isDigit() }
        }

        private fun hasNonAsciiTitleOverlap(normQuery: String, title: String): Boolean {
            val normTitle = MediaIdentityParser.normalizeForMatch(title)
            if (normQuery.isEmpty() || normTitle.isEmpty()) return false
            if (normTitle == normQuery || normTitle.contains(normQuery) || (normQuery.contains(normTitle) && normTitle.length >= 2)) {
                return true
            }
            val setA = normQuery.toSet()
            val setB = normTitle.toSet()
            val common = setA.count { it in setB }
            return common.toDouble() / minOf(setA.size, setB.size).coerceAtLeast(1).toDouble() >= 0.34
        }

        fun selectAnimeForFileNameSearch(
            animes: List<DandanplayAnimeSummary>,
            seasonHint: Int?,
            arcSubtitle: String? = null,
            mediaFormHint: MediaFormHint = MediaFormHint.UNKNOWN,
            queryTitle: String? = null,
            partHint: Int? = null,
        ): DandanplayAnimeSummary? = selectAnimeForFileNameSearchDetailed(
            animes = animes,
            seasonHint = seasonHint,
            arcSubtitle = arcSubtitle,
            mediaFormHint = mediaFormHint,
            queryTitle = queryTitle,
            partHint = partHint,
        )?.anime

        fun selectAnimeForFileNameSearchDetailed(
            animes: List<DandanplayAnimeSummary>,
            seasonHint: Int?,
            arcSubtitle: String? = null,
            mediaFormHint: MediaFormHint = MediaFormHint.UNKNOWN,
            queryTitle: String? = null,
            partHint: Int? = null,
        ): AnimeSearchSelection? {
            val valid = animes.filter { it.animeId > 0L }
            if (valid.isEmpty()) return null
            val queryIsNoise = queryTitle != null && isNoiseFileNameQuery(queryTitle)
            val normQuery = queryTitle?.let(MediaIdentityParser::normalizeForMatch)?.takeIf { it.isNotEmpty() }
            val queryIsPureAscii = normQuery != null && normQuery.all { it in 'a'..'z' || it in '0'..'9' }
            val normArc = arcSubtitle?.let(MediaIdentityParser::normalizeForMatch)?.takeIf { it.isNotEmpty() }

            if (valid.size == 1) {
                val only = valid.single()
                if (queryIsNoise) {
                    return AnimeSearchSelection(only, ambiguous = true, candidateAnimes = listOf(only))
                }
                val onlyScore = scoreDandanAnime(
                    title = only.animeTitle,
                    type = only.type,
                    normQuery = normQuery,
                    seasonHint = seasonHint,
                    partHint = partHint,
                    normArc = normArc,
                    mediaFormHint = mediaFormHint,
                )
                // 非纯拉丁查询词若与唯一候选零重合且总分过低，标低置信避免无关系杂片误中弹幕
                val lowScore = normQuery != null &&
                    !queryIsPureAscii &&
                    !hasNonAsciiTitleOverlap(normQuery, only.animeTitle) &&
                    onlyScore < 45
                return AnimeSearchSelection(only, ambiguous = lowScore, candidateAnimes = listOf(only))
            }

            if (queryIsNoise) {
                return AnimeSearchSelection(valid.first(), ambiguous = true, candidateAnimes = valid.take(5))
            }

            if (normArc != null) {
                val arcMatches = valid.filter { MediaIdentityParser.normalizeForMatch(it.animeTitle).contains(normArc) }
                if (arcMatches.size == 1) {
                    return AnimeSearchSelection(arcMatches.single(), ambiguous = false, candidateAnimes = valid.take(5))
                }
            }
            if (mediaFormHint == MediaFormHint.MOVIE) {
                val movieMatches = valid.filter { isMovieAnimeTitle(it.animeTitle, it.type) }
                if (movieMatches.size == 1) {
                    return AnimeSearchSelection(movieMatches.single(), ambiguous = false, candidateAnimes = valid.take(5))
                }
            }
            val converted = valid.map {
                DandanplayAnime(animeId = it.animeId, animeTitle = it.animeTitle, type = it.type)
            }
            val selected = selectAnimeForSeason(converted, seasonHint)
            if (selected != null) {
                val hit = valid.firstOrNull { it.animeId == selected.animeId }
                if (hit != null) {
                    return AnimeSearchSelection(hit, ambiguous = false, candidateAnimes = valid.take(5))
                }
            }

            // 以归一化标题相似度 + 形态 + 季/Part 评分替代无脑 valid.first()
            val scored = valid.map { cand ->
                cand to scoreDandanAnime(
                    title = cand.animeTitle,
                    type = cand.type,
                    normQuery = normQuery,
                    seasonHint = seasonHint,
                    partHint = partHint,
                    normArc = normArc,
                    mediaFormHint = mediaFormHint,
                )
            }.sortedByDescending { it.second }
            val top = scored[0]
            val second = scored[1]
            val lowAbsoluteScore = normQuery != null &&
                !queryIsPureAscii &&
                !hasNonAsciiTitleOverlap(normQuery, top.first.animeTitle) &&
                top.second < 45
            val ambiguous = (top.second - second.second) < 25 || lowAbsoluteScore
            return AnimeSearchSelection(
                anime = top.first,
                ambiguous = ambiguous,
                candidateAnimes = scored.take(5).map { it.first },
            )
        }

        /** 对 `/api/v2/match` 在 `!isMatched && matches.isNotEmpty()` 返回的候选做严格高置信消歧，歧义时返回 null。 */
        fun disambiguateDandanMatches(
            matches: List<DandanplayMatch>,
            fileName: String,
            signals: MediaIdentitySignals? = null,
            seasonHint: Int? = null,
            episodeHint: Int? = null,
        ): DandanplayMatch? {
            val valid = matches.filter { it.episodeId > 0L && it.animeId > 0L }
            if (valid.isEmpty()) return null
            val refTitle = signals?.seriesRoot?.takeIf { it.isNotBlank() }
                ?: signals?.queryCandidates?.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: cleanSearchKeyword(fileName)
            val normRef = MediaIdentityParser.normalizeForMatch(refTitle)
            if (normRef.isEmpty()) return null
            val effSeason = seasonHint ?: signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(fileName)
            val effEp = episodeHint ?: signals?.episodeHint
            val normArc = signals?.arcSubtitle?.let(MediaIdentityParser::normalizeForMatch)?.takeIf { it.isNotEmpty() }
            val mediaForm = signals?.mediaFormHint ?: MediaFormHint.UNKNOWN
            val isSpecial = signals?.isSpecial == true
            val specialIndex = signals?.specialIndex
            val epDecimal = signals?.episodeDecimalHint

            val scored = valid.map { cand ->
                var s = scoreDandanAnime(
                    title = cand.animeTitle,
                    type = cand.type,
                    normQuery = normRef,
                    seasonHint = effSeason,
                    partHint = signals?.partHint,
                    normArc = normArc,
                    mediaFormHint = mediaForm,
                )
                when {
                    isSpecial && specialIndex != null -> {
                        val epSpecial = EpisodeNumberExtractor.extractSpecialInfo(cand.episodeTitle)
                        if (epSpecial?.index == specialIndex) s += 55 else s -= 40
                    }
                    epDecimal != null -> {
                        val candDec = EpisodeNumberExtractor.extractFractionalEpisode(cand.episodeTitle)
                        if (candDec != null && abs(candDec - epDecimal) < 1e-6) s += 55 else s -= 40
                    }
                    effEp != null -> {
                        val candEp = EpisodeNumberExtractor.extractEpisode(cand.episodeTitle)
                        if (candEp == effEp) s += 55
                        else if (candEp != null && candEp != effEp) s -= 45
                    }
                }
                cand to s
            }.sortedByDescending { it.second }

            val top = scored[0]
            if (top.second < 100) return null
            if (scored.size >= 2 && (top.second - scored[1].second) < 40) return null
            return top.first
        }

        private fun isMovieAnimeTitle(title: String, type: String?): Boolean {
            val t = MediaIdentityParser.foldCjkVariants(title).lowercase()
            return type?.equals("movie", ignoreCase = true) == true ||
                t.contains("剧场版") || t.contains("movie")
        }

        private fun scoreDandanAnime(
            title: String,
            type: String?,
            normQuery: String?,
            seasonHint: Int?,
            partHint: Int?,
            normArc: String?,
            mediaFormHint: MediaFormHint,
        ): Int {
            var score = 0
            val normTitle = MediaIdentityParser.normalizeForMatch(title)
            if (normQuery != null && normTitle.isNotEmpty()) {
                score += when {
                    normTitle == normQuery -> 100
                    normTitle.contains(normQuery) -> 55
                    normQuery.contains(normTitle) && normTitle.length >= 2 -> 35
                    else -> {
                        val setA = normQuery.toSet()
                        val setB = normTitle.toSet()
                        val common = setA.count { it in setB }
                        ((common.toDouble() / minOf(setA.size, setB.size).coerceAtLeast(1)) * 35.0).roundToInt()
                    }
                }
            }
            if (normArc != null && normTitle.contains(normArc)) {
                score += 65
            }
            val candSeason = extractExplicitSeason(title)
            if (seasonHint != null) {
                when {
                    candSeason == seasonHint -> score += 80
                    seasonHint == 1 && candSeason == null -> score += 30
                    candSeason != null && candSeason != seasonHint -> score -= 45
                }
            } else if (candSeason == null) {
                score += 15
            }
            if (partHint != null) {
                val candPart = MediaIdentityParser.extractPartHint(title)
                if (candPart == partHint) score += 45
                else if (candPart != null && candPart != partHint) score -= 30
            }
            val isMovie = isMovieAnimeTitle(title, type)
            val isTv = type?.equals("tvseries", ignoreCase = true) == true || type?.equals("web", ignoreCase = true) == true
            when (mediaFormHint) {
                MediaFormHint.MOVIE -> {
                    if (isMovie) score += 50 else if (isTv) score -= 25
                }
                else -> {
                    if (isTv) score += 20
                    if (isMovie) score -= 30
                }
            }
            return score
        }

        fun selectAnimeForSeason(
            animes: List<DandanplayAnime>,
            season: Int?,
        ): DandanplayAnime? {
            val valid = animes.filter { it.animeId > 0L }
            if (valid.size == 1) {
                val only = valid.single()
                val targetSeason = season?.takeIf { it > 0 } ?: return only
                val explicitSeason = extractExplicitSeason(only.animeTitle)
                return when {
                    explicitSeason != null -> only.takeIf { explicitSeason == targetSeason }
                    targetSeason == 1 -> only
                    else -> null
                }
            }
            val targetSeason = season?.takeIf { it > 0 } ?: return null
            val exact = valid.filter { extractExplicitSeason(it.animeTitle) == targetSeason }
            if (exact.size == 1) return exact.single()
            if (exact.isNotEmpty() || targetSeason != 1) return null

            val unmarked = valid.filter { extractExplicitSeason(it.animeTitle) == null }
            return unmarked.singleOrNull()?.takeIf { firstSeason ->
                valid.asSequence()
                    .filterNot { candidate -> candidate === firstSeason }
                    .mapNotNull { candidate -> extractExplicitSeason(candidate.animeTitle) }
                    .all { candidateSeason -> candidateSeason > 1 }
            }
        }

        fun extractExplicitSeason(title: String): Int? =
            MediaIdentityParser.extractExplicitSeason(title)

        fun isValidIdMatchPattern(pattern: String): Boolean {
            if (pattern.length > TMDB_PATTERN_MAX_LENGTH) return false
            return runCatching { SafeRegex(pattern) }.isSuccess
        }

        fun isValidTmdbMatchPattern(pattern: String): Boolean = isValidIdMatchPattern(pattern)

        fun cleanSearchKeyword(fileName: String): String =
            MediaIdentityParser.cleanSearchKeyword(fileName)
    }
}
