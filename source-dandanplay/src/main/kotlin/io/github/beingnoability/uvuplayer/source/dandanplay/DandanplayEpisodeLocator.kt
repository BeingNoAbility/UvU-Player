package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityCjkLexicon
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.SafeRegex
import kotlin.math.abs
import kotlin.math.roundToInt

internal object DandanplayEpisodeLocator {
    const val TMDB_PATTERN_MAX_LENGTH = 64
    private const val TMDB_INPUT_MAX_LENGTH = 256

    private val NOISE_QUERY_REGEX = Regex(
        "(?i)^(?:img|vid|dsc|pxl|mov|mvi|rec|mvimg|wx_camera|screen[_\\s-]?record(?:ing)?|camera|video|movie|clip|demo|test|sample)[_\\s\\-0-9]*$|^\\d{4,}$",
    )

    fun locateEpisode(
        episodes: List<DandanplayEpisode>,
        locate: EpisodeLocateContext,
    ): DandanplayEpisode? {
        val fileSpecial = if (locate.isSpecial) null else EpisodeNumberExtractor.extractSpecialInfo(locate.fileName)
        val effectiveSpecial = locate.isSpecial ||
            (locate.episodeHint == null && locate.episodeDecimalHint == null && fileSpecial != null)
        val effectiveSpecialIdx = locate.specialIndex ?: fileSpecial?.index
        if (effectiveSpecial) {
            val idx = effectiveSpecialIdx?.takeIf { it > 0 } ?: return null
            return locateSpecialEpisode(episodes, idx)
        }

        val effectiveDecimal = locate.episodeDecimalHint
            ?: if (locate.episodeHint == null) EpisodeNumberExtractor.extractFractionalEpisode(locate.fileName) else null
        if (effectiveDecimal != null) {
            return episodes.firstOrNull { ep ->
                ep.episodeNumber?.trim()?.toDoubleOrNull()?.let { abs(it - effectiveDecimal) < 1e-6 } == true
            }
        }

        if (locate.episodeHint == 0) {
            return episodes.firstOrNull { ep -> ep.episodeNumber?.trim()?.toIntOrNull() == 0 }
        }

        locateByOffsetAndHints(episodes, locate)?.let { return it }
        if (locate.strictOffset && locate.bangumiEpisodeOffset != 0L) return null
        return if (locate.allowFileNameFallback) locateByFileNameFallback(episodes, locate) else null
    }

    private fun locateByOffsetAndHints(
        episodes: List<DandanplayEpisode>,
        locate: EpisodeLocateContext,
    ): DandanplayEpisode? {
        // 显式偏移（含目录绑定偏移）必须先于未偏移 episodeHint 评估，避免局部集号短路命中错集
        val offset = locate.bangumiEpisodeOffset
            .takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
            ?.toInt()
        if (offset != null && offset != 0) {
            if (locate.episodeHint != null) {
                val seriesNumber = locate.episodeHint - offset
                if (seriesNumber > 0) {
                    episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == seriesNumber }?.let { return it }
                }
            }
            if (locate.strictOffset) return null
        }
        if (locate.episodeHint != null) {
            episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == locate.episodeHint }?.let { return it }
        }
        if (locate.episodeOrdinalHint != null) {
            locateEpisodeByOrdinal(episodes, locate.episodeOrdinalHint)?.let { return it }
        }
        if (offset != null && offset != 0 && locate.episodeHint != null && locate.allowReverseOffset) {
            (locate.episodeHint + offset).takeIf { it > 0 }?.let { withinNumber ->
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == withinNumber }?.let { return it }
            }
        }
        val siblingMin = locate.siblingMinEpisode
        if (locate.episodeHint != null && siblingMin != null && siblingMin > 1) {
            val relative = locate.episodeHint - siblingMin + 1
            if (relative > 0) {
                episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == relative }?.let { return it }
            }
        }
        return null
    }

    private fun locateByFileNameFallback(
        episodes: List<DandanplayEpisode>,
        locate: EpisodeLocateContext,
    ): DandanplayEpisode? {
        val epNum = EpisodeNumberExtractor.extractEpisode(locate.fileName)
        if (epNum != null) {
            if (epNum == 0) {
                return episodes.firstOrNull { it.episodeNumber?.trim()?.toIntOrNull() == 0 }
            }
            episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == epNum }?.let { return it }
            val siblingMin = locate.siblingMinEpisode
            if (siblingMin != null && siblingMin > 1) {
                val relative = epNum - siblingMin + 1
                if (relative > 0) {
                    episodes.firstOrNull { it.episodeNumber?.toIntOrNull() == relative }?.let { return it }
                }
            }
        }
        // 剧场版单集兜底：当番剧仅有 1 集（或仅 1 集正片 + 若干 S1/SP 特典）且未提取到集号时直接命中该唯一正片
        if (locate.episodeHint == null && epNum == null) {
            if (episodes.size == 1) return episodes.single()
            val numbered = episodes.filter { it.episodeNumber?.trim()?.toIntOrNull()?.let { n -> n > 0 } == true }
            if (numbered.size == 1) return numbered.single()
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

    fun isValidIdMatchPattern(pattern: String): Boolean {
        if (pattern.length > TMDB_PATTERN_MAX_LENGTH) return false
        return runCatching { SafeRegex(pattern) }.isSuccess
    }

    fun isNoiseFileNameQuery(raw: String): Boolean {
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
            if (queryIsNoise) return AnimeSearchSelection(only, ambiguous = true, candidateAnimes = listOf(only))
            val onlyScore = scoreDandanAnime(only.animeTitle, only.type, normQuery, seasonHint, partHint, normArc, mediaFormHint)
            val lowScore = normQuery != null && !queryIsPureAscii &&
                !hasNonAsciiTitleOverlap(normQuery, only.animeTitle) && onlyScore < 45
            return AnimeSearchSelection(only, ambiguous = lowScore, candidateAnimes = listOf(only))
        }
        if (queryIsNoise) return AnimeSearchSelection(valid.first(), ambiguous = true, candidateAnimes = valid.take(5))

        if (normArc != null) {
            val arcMatches = valid.filter { MediaIdentityParser.normalizeForMatch(it.animeTitle).contains(normArc) }
            if (arcMatches.size == 1) return AnimeSearchSelection(arcMatches.single(), ambiguous = false, candidateAnimes = valid.take(5))
        }
        if (mediaFormHint == MediaFormHint.MOVIE) {
            val movieMatches = valid.filter { isMovieAnimeTitle(it.animeTitle, it.type) }
            if (movieMatches.size == 1) return AnimeSearchSelection(movieMatches.single(), ambiguous = false, candidateAnimes = valid.take(5))
        }
        val converted = valid.map { DandanplayAnime(animeId = it.animeId, animeTitle = it.animeTitle, type = it.type) }
        val selected = selectAnimeForSeason(converted, seasonHint)
        if (selected != null) {
            valid.firstOrNull { it.animeId == selected.animeId }?.let { hit ->
                return AnimeSearchSelection(hit, ambiguous = false, candidateAnimes = valid.take(5))
            }
        }

        val scored = valid.map { cand ->
            cand to scoreDandanAnime(cand.animeTitle, cand.type, normQuery, seasonHint, partHint, normArc, mediaFormHint)
        }.sortedByDescending { it.second }
        val top = scored[0]
        val second = scored[1]
        val lowAbsoluteScore = normQuery != null && !queryIsPureAscii &&
            !hasNonAsciiTitleOverlap(normQuery, top.first.animeTitle) && top.second < 45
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
            ?: MediaIdentityParser.cleanSearchKeyword(fileName)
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
            var s = scoreDandanAnime(cand.animeTitle, cand.type, normRef, effSeason, signals?.partHint, normArc, mediaForm)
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
            t.contains(MediaIdentityCjkLexicon.MOVIE_TERM) || t.contains("movie")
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
        if (normArc != null && normTitle.contains(normArc)) score += 65
        val candSeason = MediaIdentityParser.extractExplicitSeason(title)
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
            MediaFormHint.MOVIE -> if (isMovie) score += 50 else if (isTv) score -= 25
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
            val explicitSeason = MediaIdentityParser.extractExplicitSeason(only.animeTitle)
            return when {
                explicitSeason != null -> only.takeIf { explicitSeason == targetSeason }
                targetSeason == 1 -> only
                else -> null
            }
        }
        val targetSeason = season?.takeIf { it > 0 } ?: return null
        val exact = valid.filter { MediaIdentityParser.extractExplicitSeason(it.animeTitle) == targetSeason }
        if (exact.size == 1) return exact.single()
        if (exact.isNotEmpty() || targetSeason != 1) return null

        val unmarked = valid.filter { MediaIdentityParser.extractExplicitSeason(it.animeTitle) == null }
        return unmarked.singleOrNull()?.takeIf { firstSeason ->
            valid.asSequence()
                .filterNot { candidate -> candidate === firstSeason }
                .mapNotNull { candidate -> MediaIdentityParser.extractExplicitSeason(candidate.animeTitle) }
                .all { candidateSeason -> candidateSeason > 1 }
        }
    }
}
