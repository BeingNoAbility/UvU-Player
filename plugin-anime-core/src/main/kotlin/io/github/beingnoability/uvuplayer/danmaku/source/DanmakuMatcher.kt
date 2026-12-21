package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.domain.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.domain.MediaFormHint
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.plugin.internal.PluginSafeRegex
import io.github.beingnoability.uvuplayer.plugin.internal.runPluginCatching

data class DanmakuMatchConfig(
    val tmdbIdMatchPattern: String,
    val matchOrder: List<DanmakuMatchMethod>,
)

fun parseDanmakuMatchOrder(names: List<String>): List<DanmakuMatchMethod> =
    names.mapNotNull { name -> runCatching { DanmakuMatchMethod.valueOf(name) }.getOrNull() }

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

class DanmakuMatcher(
    private val api: DandanplayApi,
    private val sourceProvider: DanmakuSourceProvider = DandanplaySourceProvider(api),
) {
    suspend fun match(
        fileName: String,
        urlOrPath: String,
        config: DanmakuMatchConfig,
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
    ): DanmakuMatchResult? {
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
        config: DanmakuMatchConfig,
        hashProvider: (suspend () -> Pair<Long, String>?)? = null,
        databaseTmdbId: Long? = null,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        preferHash: Boolean = false,
        databaseBangumiSubjectId: Long? = null,
        seriesTitleHint: String? = null,
    ): DanmakuMatchResult? {
        val season = seasonHint ?: EpisodeNumberExtractor.extractSeason(fileName)
        if (preferHash) {
            return hashProvider?.let { provider ->
                provider()?.let { (size, hash) -> sourceProvider.match(fileName, hash, size) }
            }
        }
        for (method in config.matchOrder) {
            when (method) {
                DanmakuMatchMethod.BANGUMI_DATABASE -> {
                    databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                        matchByBangumiSubject(
                            subjectId = subjectId,
                            fileName = fileName,
                            seriesTitleHint = seriesTitleHint,
                            season = season,
                            episodeHint = episodeHint,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                        )?.let { return it }
                    }
                }
                DanmakuMatchMethod.TMDB_DATABASE -> {
                    databaseTmdbId?.takeIf { it > 0L }?.let { tmdbId ->
                        matchByTmdb(
                            tmdbId = tmdbId,
                            fileName = fileName,
                            season = season,
                            episodeHint = episodeHint,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                            matchMethod = DanmakuMatchMethod.TMDB_DATABASE,
                        )?.let { return it }
                    }
                    if (DanmakuMatchMethod.BANGUMI_DATABASE !in config.matchOrder) {
                        databaseBangumiSubjectId?.takeIf { it > 0L }?.let { subjectId ->
                            matchByBangumiSubject(
                                subjectId = subjectId,
                                fileName = fileName,
                                seriesTitleHint = seriesTitleHint,
                                season = season,
                                episodeHint = episodeHint,
                                episodeOrdinalHint = episodeOrdinalHint,
                                bangumiEpisodeOffset = bangumiEpisodeOffset,
                            )?.let { return it }
                        }
                    }
                }
                DanmakuMatchMethod.TMDB_PATH -> {
                    val pathTmdbId = extractTmdbId(urlOrPath, config.tmdbIdMatchPattern)
                    val databaseWillTry = DanmakuMatchMethod.TMDB_DATABASE in config.matchOrder
                    if (pathTmdbId != null && (pathTmdbId != databaseTmdbId || !databaseWillTry)) {
                        matchByTmdb(
                            tmdbId = pathTmdbId,
                            fileName = fileName,
                            season = season,
                            episodeHint = episodeHint,
                            episodeOrdinalHint = episodeOrdinalHint,
                            bangumiEpisodeOffset = bangumiEpisodeOffset,
                            matchMethod = DanmakuMatchMethod.TMDB_PATH,
                        )?.let { return it }
                    }
                }
                DanmakuMatchMethod.HASH -> {
                    if (hashProvider != null) {
                        hashProvider()?.let { (size, hash) ->
                            sourceProvider.match(fileName, hash, size)?.let { return it }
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
        matchMethod: DanmakuMatchMethod = DanmakuMatchMethod.TMDB_QUICK,
    ): DanmakuMatchResult? = runPluginCatching {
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
            )?.let { ep -> candidate to ep }
        }
        val target = located ?: return@runPluginCatching null
        DanmakuMatchResult(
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
            val episodes = runPluginCatching { api.bangumi(candidate.animeId).bangumi?.episodes }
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
    ): Long? = runPluginCatching {
        if (subjectId <= 0L) return@runPluginCatching null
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
        if (candidates.isEmpty()) return@runPluginCatching null
        val bridged = candidates.values.filter { it.bangumiId?.toLongOrNull() == subjectId }
        if (bridged.size == 1) return@runPluginCatching bridged.single().animeId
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
    ): DanmakuMatchResult? = runPluginCatching {
        if (subjectId <= 0L) return@runPluginCatching null
        val titleKeywords = seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            listOfNotNull(
                raw,
                cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw },
            )
        }.orEmpty()
        val keywords = titleKeywords.ifEmpty {
            listOfNotNull(cleanSearchKeyword(fileName).takeIf { it.isNotBlank() })
        }
        if (keywords.isEmpty()) return@runPluginCatching null
        val animeId = resolveAnimeIdByBangumiSubject(
            subjectId = subjectId,
            keywords = keywords,
            seasonHint = season,
        ) ?: return@runPluginCatching null
        matchByAnimeId(
            animeId = animeId,
            fileName = fileName,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            matchMethod = DanmakuMatchMethod.BANGUMI_DATABASE,
        )
    }.getOrNull()

    suspend fun matchByAnimeId(
        animeId: Long,
        fileName: String,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        matchMethod: DanmakuMatchMethod = DanmakuMatchMethod.DANDANPLAY_DATABASE,
    ): DanmakuMatchResult? = runPluginCatching {
        if (animeId <= 0L) return@runPluginCatching null
        val bangumi = api.bangumi(animeId).bangumi ?: return@runPluginCatching null
        if (bangumi.animeId > 0L && bangumi.animeId != animeId) return@runPluginCatching null
        val episode = locateEpisode(
            episodes = bangumi.episodes,
            fileName = fileName,
            episodeHint = episodeHint,
            episodeOrdinalHint = episodeOrdinalHint,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
            allowFileNameFallback = bangumiEpisodeOffset == 0L,
        ) ?: return@runPluginCatching null
        DanmakuMatchResult(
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
    ): DanmakuMatchResult? = runPluginCatching {
        val keywords = buildList {
            seriesTitleHint?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
                add(raw)
                cleanSearchKeyword(raw).takeIf { it.isNotBlank() && it != raw }?.let(::add)
            }
            signals?.queryCandidates?.forEach(::add)
            cleanSearchKeyword(fileName).takeIf { it.isNotBlank() }?.let(::add)
        }.distinct().take(4)
        if (keywords.isEmpty()) return@runPluginCatching null
        val effectiveSeason = seasonHint ?: signals?.seasonHint ?: EpisodeNumberExtractor.extractSeason(fileName)
        val effectiveEpisode = episodeHint ?: signals?.episodeHint
        val siblingMinEp = signals?.siblingMinEpisode
        for (keyword in keywords) {
            val search = api.searchAnime(keyword)
            val anime = selectAnimeForFileNameSearch(
                animes = search.animes,
                seasonHint = effectiveSeason,
                arcSubtitle = signals?.arcSubtitle,
                mediaFormHint = signals?.mediaFormHint ?: MediaFormHint.UNKNOWN,
            ) ?: continue
            val ep = locateEpisode(
                animeId = anime.animeId,
                fileName = fileName,
                episodeHint = effectiveEpisode,
                episodeOrdinalHint = episodeOrdinalHint,
                bangumiEpisodeOffset = bangumiEpisodeOffset,
                siblingMinEpisode = siblingMinEp,
            ) ?: continue
            return@runPluginCatching DanmakuMatchResult(
                episodeId = ep.episodeId,
                animeId = anime.animeId,
                animeTitle = anime.animeTitle,
                episodeTitle = ep.episodeTitle,
                shift = 0,
                matchMethod = DanmakuMatchMethod.FILENAME_SEARCH,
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
        )
    }

    internal fun locateEpisode(
        episodes: List<DandanplayEpisode>,
        fileName: String,
        episodeHint: Int? = null,
        episodeOrdinalHint: Int? = null,
        bangumiEpisodeOffset: Long = 0L,
        allowReverseOffset: Boolean = false,
        allowFileNameFallback: Boolean = true,
        siblingMinEpisode: Int? = null,
    ): DandanplayEpisode? {
        if (episodeHint != null) {
            episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == episodeHint }?.let { return it }
        }
        val offset = bangumiEpisodeOffset.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        if (offset != null && offset != 0 && episodeHint != null) {
            (episodeHint - offset).takeIf { it > 0 }?.let { seriesNumber ->
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == seriesNumber }?.let { return it }
            }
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
        val regex = PluginSafeRegex(pattern)
        val match = regex.find(urlOrPath.take(TMDB_INPUT_MAX_LENGTH)) ?: return@runCatching null
        match.groupValues.drop(1).lastOrNull { it.isNotEmpty() }?.toLongOrNull()
    }.getOrNull()

    companion object {
        const val TMDB_PATTERN_MAX_LENGTH = 64
        private const val TMDB_INPUT_MAX_LENGTH = 256
        private const val MAX_BANGUMI_SEARCH_KEYWORDS = 3

        fun selectAnimeForFileNameSearch(
            animes: List<DandanplayAnimeSummary>,
            seasonHint: Int?,
            arcSubtitle: String? = null,
            mediaFormHint: MediaFormHint = MediaFormHint.UNKNOWN,
        ): DandanplayAnimeSummary? {
            val valid = animes.filter { it.animeId > 0L }
            if (valid.isEmpty()) return null
            val normArc = arcSubtitle?.let(MediaIdentityParser::normalizeForMatch)?.takeIf { it.isNotEmpty() }
            if (normArc != null) {
                val arcMatches = valid.filter { MediaIdentityParser.normalizeForMatch(it.animeTitle).contains(normArc) }
                if (arcMatches.size == 1) return arcMatches.single()
            }
            if (mediaFormHint == MediaFormHint.MOVIE) {
                val movieMatches = valid.filter {
                    val t = MediaIdentityParser.foldCjkVariants(it.animeTitle).lowercase()
                    it.type?.equals("movie", ignoreCase = true) == true ||
                        t.contains("剧场版") || t.contains("movie")
                }
                if (movieMatches.size == 1) return movieMatches.single()
            }
            val converted = valid.map {
                DandanplayAnime(animeId = it.animeId, animeTitle = it.animeTitle, type = it.type)
            }
            val selected = selectAnimeForSeason(converted, seasonHint)
            return if (selected != null) {
                valid.firstOrNull { it.animeId == selected.animeId } ?: valid.first()
            } else {
                valid.first()
            }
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

        fun extractExplicitSeason(title: String): Int? {
            val patterns = listOf(
                Regex("(?i)\\bseason\\s*[-_. ]*(\\d{1,2})\\b"),
                Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b"),
                Regex("(?i)(?:^|[\\s._-])s(\\d{1,2})(?:$|[\\s._-])"),
                Regex("第\\s*(\\d{1,2})\\s*[季期]"),
            )
            patterns.asSequence()
                .mapNotNull { pattern -> pattern.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                .firstOrNull { it > 0 }
                ?.let { return it }
            val chinese = Regex("第\\s*([一二三四五六七八九十两]{1,3})\\s*[季期]")
                .find(title)
                ?.groupValues
                ?.getOrNull(1)
            chinese?.let(::parseChineseSeason)?.let { return it }
            return Regex("(?i)\\bs\\s*(\\d{1,2})\\b").find(title)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        }

        private fun parseChineseSeason(value: String): Int? {
            fun digit(char: Char): Int? = when (char) {
                '一' -> 1
                '二', '两' -> 2
                '三' -> 3
                '四' -> 4
                '五' -> 5
                '六' -> 6
                '七' -> 7
                '八' -> 8
                '九' -> 9
                else -> null
            }
            val tenIndex = value.indexOf('十')
            return if (tenIndex >= 0) {
                val tens = value.getOrNull(tenIndex - 1)?.let(::digit) ?: 1
                val ones = value.getOrNull(tenIndex + 1)?.let(::digit) ?: 0
                (tens * 10 + ones).takeIf { it in 1..99 }
            } else {
                value.singleOrNull()?.let(::digit)
            }
        }

        fun isValidIdMatchPattern(pattern: String): Boolean {
            if (pattern.length > TMDB_PATTERN_MAX_LENGTH) return false
            return runCatching { PluginSafeRegex(pattern) }.isSuccess
        }

        fun isValidTmdbMatchPattern(pattern: String): Boolean = isValidIdMatchPattern(pattern)

        fun cleanSearchKeyword(fileName: String): String {
            var s = if (lastSegmentIsMediaExtension(fileName)) fileName.substringBeforeLast('.') else fileName
            s = Regex("\\[[^\\]]*\\]").replace(s, " ")
            s = Regex("【[^】]*】").replace(s, " ")
            s = Regex("(?i)\\d{3,4}p|\\b4k\\b|\\b\\d{2,3}fps\\b").replace(s, " ")
            val epMarker = Regex("(?i)S\\d{1,2}\\s*E\\d{1,3}|(?i)\\bEP?\\s*\\d{1,3}\\b|第\\s*\\d{1,3}\\s*[话話集]|[-\\s]\\d{1,3}\\b")
            val cut = epMarker.find(s)?.range?.first ?: s.length
            s = s.substring(0, cut)
            s = s.replace(Regex("[-_·]"), " ").replace(Regex("\\s+"), " ").trim()
            return if (s.length > 40) s.take(40).trim() else s
        }

        private fun lastSegmentIsMediaExtension(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.length - 1) return false
            return name.substring(dot + 1).lowercase() in MEDIA_EXTENSIONS
        }

        private val MEDIA_EXTENSIONS = setOf(
            "mkv", "mp4", "avi", "ts", "m2ts", "webm", "flv", "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "3gp",
        )
    }
}
