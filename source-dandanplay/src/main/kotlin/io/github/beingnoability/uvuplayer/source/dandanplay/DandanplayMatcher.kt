package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

class DandanplayMatcher(
    private val api: DandanplayApi,
    private val sourceProvider: DandanplayCommentFetcher = DandanplayCommentFetcher(api),
    private val monotonicClockMs: () -> Long = defaultMonotonicClockMs,
    private val softTimeBudgetMs: Long = DEFAULT_SOFT_TIME_BUDGET_MS,
    private val hardTimeBudgetMs: Long = DEFAULT_HARD_TIME_BUDGET_MS,
) {
    suspend fun match(query: DandanplayMatchQuery): DandanplayMatchResult? {
        val startedAtMs = monotonicClockMs()
        var priorityFailure: Throwable? = null
        val priorityResult = runSourceCatching {
            matchByPriority(
                query = query,
                budgetStartMs = startedAtMs,
                onFailure = { err -> priorityFailure = err },
            )
        }.onFailure { err ->
            priorityFailure = err
        }.getOrNull()
        if (priorityResult != null) return priorityResult

        val fatalPriorityErr = priorityFailure?.takeIf(::isPropagatableNetworkError)
        if (query.preferHash) {
            if (fatalPriorityErr != null) throw fatalPriorityErr
            return null
        }
        if ((monotonicClockMs() - startedAtMs).coerceAtLeast(0L) >= hardTimeBudgetMs ||
            fatalPriorityErr is DandanplayCircuitOpenException ||
            (fatalPriorityErr is DandanplayHttpException && (fatalPriorityErr.statusCode == 429 || fatalPriorityErr.statusCode == 401 || fatalPriorityErr.statusCode == 403))
        ) {
            if (fatalPriorityErr != null) throw fatalPriorityErr
            return null
        }
        return matchByFileName(query = query, budgetStartMs = startedAtMs)
    }

    suspend fun matchByPriority(
        query: DandanplayMatchQuery,
        budgetStartMs: Long = monotonicClockMs(),
        onFailure: ((Throwable) -> Unit)? = null,
    ): DandanplayMatchResult? {
        val season = query.seasonHint ?: query.signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(query.fileName)
        val effEp = query.episodeHint ?: query.signals?.episodeHint
        val locate = EpisodeLocateContext(
            fileName = query.fileName,
            episodeHint = effEp,
            episodeOrdinalHint = query.episodeOrdinalHint,
            bangumiEpisodeOffset = query.bangumiEpisodeOffset,
            isSpecial = query.signals?.isSpecial == true,
            specialIndex = query.signals?.specialIndex,
            episodeDecimalHint = query.signals?.episodeDecimalHint,
        )
        if (query.preferHash) {
            return runHashStep(query, season, effEp, onFailure)
        }
        for (method in query.config.matchOrder) {
            if (isBudgetExhausted(budgetStartMs)) break
            dispatchPriorityMethod(method, query, season, locate, budgetStartMs, onFailure)?.let { return it }
        }
        return null
    }

    private suspend fun dispatchPriorityMethod(
        method: DandanplayMatchMethod,
        query: DandanplayMatchQuery,
        season: Int?,
        locate: EpisodeLocateContext,
        budgetStartMs: Long,
        onFailure: ((Throwable) -> Unit)?,
    ): DandanplayMatchResult? = when (method) {
        DandanplayMatchMethod.BANGUMI_DATABASE -> {
            query.databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                matchByBangumiSubject(subjectId, locate, query.seriesTitleHint, season, budgetStartMs, onFailure)
            }
        }
        DandanplayMatchMethod.TMDB_DATABASE -> {
            val tmdbHit = query.databaseTmdbId?.takeIf { it > 0L }?.let { tmdbId ->
                matchByTmdb(tmdbId, season, locate, DandanplayMatchMethod.TMDB_DATABASE, onFailure)
            }
            if (tmdbHit != null) {
                tmdbHit
            } else if (!isBudgetExhausted(budgetStartMs) && DandanplayMatchMethod.BANGUMI_DATABASE !in query.config.matchOrder) {
                query.databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                    matchByBangumiSubject(subjectId, locate, query.seriesTitleHint, season, budgetStartMs, onFailure)
                }
            } else {
                null
            }
        }
        DandanplayMatchMethod.TMDB_PATH -> {
            val pathTmdbId = extractTmdbId(query.urlOrPath, query.config.tmdbIdMatchPattern)
            val databaseWillTry = DandanplayMatchMethod.TMDB_DATABASE in query.config.matchOrder
            if (pathTmdbId != null && (pathTmdbId != query.databaseTmdbId || !databaseWillTry)) {
                matchByTmdb(pathTmdbId, season, locate, DandanplayMatchMethod.TMDB_PATH, onFailure)
            } else {
                null
            }
        }
        DandanplayMatchMethod.HASH -> runHashStep(query, season, locate.episodeHint, onFailure)
        else -> null
    }

    private suspend fun runHashStep(
        query: DandanplayMatchQuery,
        season: Int?,
        effEp: Int?,
        onFailure: ((Throwable) -> Unit)?,
    ): DandanplayMatchResult? {
        val provider = query.hashProvider ?: return null
        val (size, hash) = provider() ?: return null
        val res = runSourceCatching { api.match(query.fileName, hash, size) }
        if (res.isFailure) {
            res.exceptionOrNull()?.let { onFailure?.invoke(it) }
            return null
        }
        val resp = res.getOrThrow()
        if (resp.isMatched) {
            return resp.matches.firstOrNull()?.let {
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
        if (resp.matches.isEmpty()) return null
        val chosen = DandanplayEpisodeLocator.disambiguateDandanMatches(
            matches = resp.matches,
            fileName = query.fileName,
            signals = query.signals,
            seasonHint = season,
            episodeHint = effEp,
        ) ?: return null
        return DandanplayMatchResult(
            episodeId = chosen.episodeId,
            animeId = chosen.animeId,
            animeTitle = chosen.animeTitle,
            episodeTitle = chosen.episodeTitle,
            shift = chosen.shift,
            matchMethod = DandanplayMatchMethod.FILENAME_SEARCH,
        )
    }

    suspend fun matchByTmdb(
        tmdbId: Long,
        season: Int?,
        locate: EpisodeLocateContext,
        matchMethod: DandanplayMatchMethod = DandanplayMatchMethod.TMDB_DATABASE,
        onFailure: ((Throwable) -> Unit)? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        val search = api.searchEpisodesByTmdb(tmdbId)
        val anime = DandanplayEpisodeLocator.selectAnimeForSeason(search.animes, season)
        val hasSeriesOffset = locate.bangumiEpisodeOffset != 0L
        val located = anime?.let {
            locateEpisode(
                animeId = it.animeId,
                locate = locate.copy(allowFileNameFallback = !hasSeriesOffset),
            )?.let { ep -> it to ep }
        } ?: locateEpisodeInSeriesCoveringCandidate(
            animes = search.animes,
            excludedAnimeId = anime?.animeId,
            episodeHint = locate.episodeHint,
            bangumiEpisodeOffset = locate.bangumiEpisodeOffset,
        )?.let { candidate ->
            locateEpisode(
                animeId = candidate.animeId,
                locate = locate.copy(
                    episodeOrdinalHint = null,
                    allowReverseOffset = true,
                    allowFileNameFallback = true,
                ),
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
    }.onFailure { err -> onFailure?.invoke(err) }.getOrNull()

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
        return uniqueHits.distinctBy { it.animeId }.singleOrNull()
    }

    suspend fun resolveAnimeIdByBangumiSubject(
        subjectId: Long,
        keywords: List<String>,
        seasonHint: Int? = null,
        budgetStartMs: Long = monotonicClockMs(),
        onFailure: ((Throwable) -> Unit)? = null,
    ): Long? = runSourceCatching {
        if (subjectId <= 0L) return@runSourceCatching null
        val candidates = linkedMapOf<Long, DandanplayAnimeSummary>()
        for (keyword in keywords.asSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_BANGUMI_SEARCH_KEYWORDS)) {
            if (isBudgetExhausted(budgetStartMs)) break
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
        DandanplayEpisodeLocator.selectAnimeForSeason(forArbitration, seasonHint)?.animeId
    }.onFailure { err -> onFailure?.invoke(err) }.getOrNull()

    suspend fun matchByBangumiSubject(
        subjectId: Long,
        locate: EpisodeLocateContext,
        seriesTitleHint: String? = null,
        season: Int? = null,
        budgetStartMs: Long = monotonicClockMs(),
        onFailure: ((Throwable) -> Unit)? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        if (subjectId <= 0L) return@runSourceCatching null
        val titleKeywords = seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            listOfNotNull(
                raw,
                cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw },
            )
        }.orEmpty()
        val keywords = titleKeywords.ifEmpty {
            listOfNotNull(cleanSearchKeyword(locate.fileName).takeIf { it.isNotBlank() })
        }
        if (keywords.isEmpty()) return@runSourceCatching null
        val animeId = resolveAnimeIdByBangumiSubject(
            subjectId = subjectId,
            keywords = keywords,
            seasonHint = season,
            budgetStartMs = budgetStartMs,
            onFailure = onFailure,
        ) ?: return@runSourceCatching null
        matchByAnimeId(
            animeId = animeId,
            locate = locate,
            matchMethod = DandanplayMatchMethod.BANGUMI_DATABASE,
        )
    }.onFailure { err -> onFailure?.invoke(err) }.getOrNull()

    suspend fun matchByAnimeId(
        animeId: Long,
        locate: EpisodeLocateContext,
        matchMethod: DandanplayMatchMethod = DandanplayMatchMethod.BANGUMI_DATABASE,
        onFailure: ((Throwable) -> Unit)? = null,
    ): DandanplayMatchResult? = runSourceCatching {
        if (animeId <= 0L) return@runSourceCatching null
        val bangumi = api.bangumi(animeId).bangumi ?: return@runSourceCatching null
        if (bangumi.animeId > 0L && bangumi.animeId != animeId) return@runSourceCatching null
        val episode = locateEpisode(
            episodes = bangumi.episodes,
            locate = locate.copy(allowFileNameFallback = locate.bangumiEpisodeOffset == 0L),
        ) ?: return@runSourceCatching null
        DandanplayMatchResult(
            episodeId = episode.episodeId,
            animeId = animeId,
            animeTitle = bangumi.animeTitle,
            episodeTitle = episode.episodeTitle,
            shift = 0,
            matchMethod = matchMethod,
        )
    }.onFailure { err -> onFailure?.invoke(err) }.getOrNull()

    suspend fun matchByFileName(
        query: DandanplayMatchQuery,
        budgetStartMs: Long = monotonicClockMs(),
    ): DandanplayMatchResult? {
        val keywords = buildFileNameSearchKeywords(query)
        if (keywords.isEmpty()) return null
        val signals = query.signals
        val effectiveSeason = query.seasonHint ?: signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(query.fileName)
        val locate = EpisodeLocateContext(
            fileName = query.fileName,
            episodeHint = query.episodeHint ?: signals?.episodeHint,
            episodeOrdinalHint = query.episodeOrdinalHint,
            bangumiEpisodeOffset = query.bangumiEpisodeOffset,
            siblingMinEpisode = signals?.siblingMinEpisode,
            isSpecial = signals?.isSpecial == true,
            specialIndex = signals?.specialIndex,
            episodeDecimalHint = signals?.episodeDecimalHint,
        )
        var fallbackCandidates: List<DandanplayAnimeSummary> = emptyList()
        var hadSuccess = false
        var lastError: Throwable? = null

        for (keyword in keywords) {
            if (fallbackCandidates.isNotEmpty() && elapsedMs(budgetStartMs) >= softTimeBudgetMs) break
            val remainingHardMs = (hardTimeBudgetMs - elapsedMs(budgetStartMs)).coerceAtLeast(0L)
            if (remainingHardMs <= 0L) break
            val searchRes = searchAnimeWithBudget(keyword, remainingHardMs, fallbackCandidates.isNotEmpty()) ?: break
            if (searchRes.isFailure) {
                val err = searchRes.exceptionOrNull()
                lastError = err
                if (isTerminalSearchError(err) || elapsedMs(budgetStartMs) >= softTimeBudgetMs) break
                continue
            }
            hadSuccess = true
            val selection = DandanplayEpisodeLocator.selectAnimeForFileNameSearchDetailed(
                animes = searchRes.getOrThrow().animes,
                seasonHint = effectiveSeason,
                arcSubtitle = signals?.arcSubtitle,
                mediaFormHint = signals?.mediaFormHint ?: MediaFormHint.UNKNOWN,
                queryTitle = keyword,
                partHint = signals?.partHint,
            ) ?: continue
            if (fallbackCandidates.isEmpty() && selection.candidateAnimes.isNotEmpty()) {
                fallbackCandidates = selection.candidateAnimes
            }
            if (selection.ambiguous) {
                if (elapsedMs(budgetStartMs) >= softTimeBudgetMs) break
                continue
            }
            val epRes = runSourceCatching { locateEpisode(selection.anime.animeId, locate) }
            if (epRes.isFailure) {
                lastError = epRes.exceptionOrNull()
                if (elapsedMs(budgetStartMs) >= softTimeBudgetMs) break
                continue
            }
            val ep = epRes.getOrNull() ?: continue
            return DandanplayMatchResult(
                episodeId = ep.episodeId,
                animeId = selection.anime.animeId,
                animeTitle = selection.anime.animeTitle,
                episodeTitle = ep.episodeTitle,
                shift = 0,
                matchMethod = DandanplayMatchMethod.FILENAME_SEARCH,
                ambiguous = false,
                candidateAnimes = selection.candidateAnimes,
            )
        }
        return finalizeFileNameSearchFallback(fallbackCandidates, hadSuccess, lastError)
    }

    private fun buildFileNameSearchKeywords(query: DandanplayMatchQuery): List<String> = buildList {
        query.seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            add(raw)
            cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw }?.let(::add)
        }
        query.signals?.queryCandidates?.forEach(::add)
        cleanSearchKeyword(query.fileName).takeIf { it.isNotBlank() }?.let(::add)
    }.map(String::trim)
        .filter { it.isNotEmpty() && !DandanplayEpisodeLocator.isNoiseFileNameQuery(it) }
        .distinct()
        .take(4)

    private suspend fun searchAnimeWithBudget(
        keyword: String,
        remainingHardMs: Long,
        hasFallbackCandidates: Boolean,
    ): Result<DandanplaySearchAnimeResponse>? = if (hasFallbackCandidates) {
        withTimeoutOrNull(remainingHardMs) { runSourceCatching { api.searchAnime(keyword) } }
    } else {
        runSourceCatching { api.searchAnime(keyword) }
    }

    private fun finalizeFileNameSearchFallback(
        fallbackCandidates: List<DandanplayAnimeSummary>,
        hadSuccess: Boolean,
        lastError: Throwable?,
    ): DandanplayMatchResult? {
        if (fallbackCandidates.isNotEmpty()) {
            val first = fallbackCandidates.first()
            return DandanplayMatchResult(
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
        if (!hadSuccess && lastError != null && isPropagatableNetworkError(lastError)) {
            throw lastError
        }
        return null
    }

    private fun elapsedMs(budgetStartMs: Long): Long = (monotonicClockMs() - budgetStartMs).coerceAtLeast(0L)

    private fun isBudgetExhausted(budgetStartMs: Long): Boolean = elapsedMs(budgetStartMs) >= hardTimeBudgetMs

    private fun isTerminalSearchError(err: Throwable?): Boolean =
        err is DandanplayCircuitOpenException ||
            (err is DandanplayHttpException && (err.statusCode == 429 || err.statusCode == 401 || err.statusCode == 403))

    private fun isPropagatableNetworkError(err: Throwable): Boolean =
        err is DandanplayTimeoutException || isTerminalSearchError(err)

    private suspend fun locateEpisode(
        animeId: Long,
        locate: EpisodeLocateContext,
    ): DandanplayEpisode? {
        val bangumi = api.bangumi(animeId)
        val episodes = bangumi.bangumi?.episodes ?: return null
        return locateEpisode(episodes = episodes, locate = locate)
    }

    fun locateEpisode(
        episodes: List<DandanplayEpisode>,
        locate: EpisodeLocateContext,
    ): DandanplayEpisode? = DandanplayEpisodeLocator.locateEpisode(episodes, locate)

    fun extractTmdbId(urlOrPath: String, pattern: String): Long? =
        DandanplayEpisodeLocator.extractTmdbId(urlOrPath, pattern)

    companion object {
        private val monotonicOrigin = TimeSource.Monotonic.markNow()
        private val defaultMonotonicClockMs: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }
        const val DEFAULT_SOFT_TIME_BUDGET_MS = 12_000L
        const val DEFAULT_HARD_TIME_BUDGET_MS = 16_000L
        const val TMDB_PATTERN_MAX_LENGTH = DandanplayEpisodeLocator.TMDB_PATTERN_MAX_LENGTH
        private const val MAX_BANGUMI_SEARCH_KEYWORDS = 3

        internal fun isNoiseFileNameQuery(raw: String): Boolean =
            DandanplayEpisodeLocator.isNoiseFileNameQuery(raw)

        fun selectAnimeForFileNameSearchDetailed(
            animes: List<DandanplayAnimeSummary>,
            seasonHint: Int?,
            arcSubtitle: String? = null,
            mediaFormHint: MediaFormHint = MediaFormHint.UNKNOWN,
            queryTitle: String? = null,
            partHint: Int? = null,
        ): AnimeSearchSelection? = DandanplayEpisodeLocator.selectAnimeForFileNameSearchDetailed(
            animes = animes,
            seasonHint = seasonHint,
            arcSubtitle = arcSubtitle,
            mediaFormHint = mediaFormHint,
            queryTitle = queryTitle,
            partHint = partHint,
        )

        fun disambiguateDandanMatches(
            matches: List<DandanplayMatch>,
            fileName: String,
            signals: MediaIdentitySignals? = null,
            seasonHint: Int? = null,
            episodeHint: Int? = null,
        ): DandanplayMatch? = DandanplayEpisodeLocator.disambiguateDandanMatches(
            matches = matches,
            fileName = fileName,
            signals = signals,
            seasonHint = seasonHint,
            episodeHint = episodeHint,
        )

        fun selectAnimeForSeason(
            animes: List<DandanplayAnime>,
            season: Int?,
        ): DandanplayAnime? = DandanplayEpisodeLocator.selectAnimeForSeason(animes, season)

        fun extractExplicitSeason(title: String): Int? =
            MediaIdentityParser.extractExplicitSeason(title)

        fun isValidIdMatchPattern(pattern: String): Boolean =
            DandanplayEpisodeLocator.isValidIdMatchPattern(pattern)

        fun isValidTmdbMatchPattern(pattern: String): Boolean = isValidIdMatchPattern(pattern)

        fun cleanSearchKeyword(fileName: String): String =
            MediaIdentityParser.cleanSearchKeyword(fileName)
    }
}
