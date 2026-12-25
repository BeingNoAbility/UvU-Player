package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

internal data class BangumiEpisodeLocateSpec(
    val episodeNumber: Int? = null,
    val allowCumulativeSortFallback: Boolean = false,
    val siblingMinEpisode: Int? = null,
    val allowZero: Boolean = false,
    val isSpecial: Boolean = false,
    val specialIndex: Int? = null,
    val episodeDecimalHint: Double? = null,
)

internal data class BangumiSelectionResult(
    val chosen: BangumiCandidate?,
    val conflict: Boolean,
    val topScore: Int = 0,
    val margin: Int = 0,
    val rankedTopTwo: List<BangumiCandidate> = emptyList(),
)

internal object BangumiCandidateScoring {
    private const val BANGUMI_ANIME_TYPE = 2
    private const val DECISIVE_SCORE_MARGIN = 35
    private const val NEW_ANIME_WINDOW_MS = 180L * 24L * 60L * 60L * 1_000L
    internal val MOVIE_PLATFORMS = BangumiCjkLexicon.MOVIE_PLATFORMS
    internal val TV_SERIES_PLATFORMS = BangumiCjkLexicon.TV_SERIES_PLATFORMS

    private val CANDIDATE_PART_REGEX = Regex(
        """(?i)(?:\b(?:part|cour)\s*[.\-_]?\s*(0?[1-9]|II|III|IV)\b|第\s*([1-4一二三四])\s*(?:部分|クール))""",
    )
    private val CANDIDATE_PART2_TEXT_REGEX = Regex(
        """(下半|後編|后编|後篇|后篇|第2クール|2nd\s+cour|(?:^|[\s._\-(\[【])(?:后|後)半(?:$|[\s._\-)\]】季篇]))""",
        RegexOption.IGNORE_CASE,
    )
    private val CANDIDATE_PART1_TEXT_REGEX = Regex(
        """(上半|前編|前编|前篇|第1クール|1st\s+cour|(?:^|[\s._\-(\[【])前半(?:$|[\s._\-)\]】季篇]))""",
        RegexOption.IGNORE_CASE,
    )
    private val NOISE_VIDEO_QUERY_REGEX = Regex(
        "(?i)^(?:img|vid|dsc|pxl|mov|mvi|rec|mvimg|wx_camera|screen[_\\s-]?record(?:ing)?|camera|video|movie|clip|demo|test|sample)[_\\s\\-0-9]*$|^\\d{4,}$",
    )

    internal fun resolveEpisodeFromList(
        episodes: List<BangumiEpisodeRef>,
        spec: BangumiEpisodeLocateSpec,
    ): Pair<BangumiEpisodeRef?, Boolean> {
        if (spec.isSpecial) {
            return mapEpisodeOutcome(
                mapBangumiEpisode(
                    localEpisodeNumber = 0L,
                    remoteEpisodes = episodes,
                    options = BangumiEpisodeMapOptions(isSpecial = true, specialIndex = spec.specialIndex),
                ),
            )
        }
        if (spec.episodeDecimalHint != null) {
            return mapEpisodeOutcome(
                mapBangumiEpisode(
                    localEpisodeNumber = 0L,
                    remoteEpisodes = episodes,
                    options = BangumiEpisodeMapOptions(episodeDecimalHint = spec.episodeDecimalHint),
                ),
            )
        }
        val epNum = spec.episodeNumber ?: return episodes.firstOrNull { it.id > 0L && it.type == 0 } to false
        if (epNum < 0 || (epNum == 0 && !spec.allowZero)) return null to false
        return mapEpisodeOutcome(
            mapBangumiEpisode(
                localEpisodeNumber = epNum.toLong(),
                remoteEpisodes = episodes,
                options = BangumiEpisodeMapOptions(
                    allowCumulativeSortFallback = spec.allowCumulativeSortFallback,
                    siblingMinEpisode = spec.siblingMinEpisode,
                    allowZero = spec.allowZero,
                ),
            ),
        )
    }

    private fun mapEpisodeOutcome(mapping: BangumiEpisodeMapping): Pair<BangumiEpisodeRef?, Boolean> = when (mapping) {
        is BangumiEpisodeMapping.Mapped -> mapping.episode to false
        is BangumiEpisodeMapping.Conflict -> null to true
        else -> null to false
    }

    internal fun disambiguateCandidates(
        candidates: List<BangumiCandidate>,
        queryTitle: String,
        targetSeason: Int?,
        episodeNumber: Int?,
        signals: MediaIdentitySignals? = null,
        allowedTypes: List<Int> = listOf(BANGUMI_ANIME_TYPE),
    ): BangumiSelectionResult {
        val valid = candidates.filter { it.subjectId > 0L && (it.type == null || it.type in allowedTypes) }
        if (valid.isEmpty()) return BangumiSelectionResult(null, conflict = false)

        val referenceTitles = listOfNotNull(
            queryTitle.takeIf { it.isNotBlank() },
            signals?.seriesRoot?.takeIf { it.isNotBlank() },
        ).distinct()
        if (referenceTitles.isNotEmpty() && referenceTitles.all(::isNoiseVideoQuery)) {
            return BangumiSelectionResult(chosen = valid.first(), conflict = true, topScore = 0, margin = 0, rankedTopTwo = valid.take(2))
        }
        val plausible = filterPlausibleCandidates(valid, referenceTitles, signals, targetSeason)
            ?: return BangumiSelectionResult(null, conflict = false)

        if (plausible.size == 1) {
            return evaluateSingleCandidate(plausible.single(), referenceTitles, queryTitle, targetSeason, episodeNumber, signals)
        }

        val narrowed = narrowCandidatesBySeasonTitleAndLength(plausible, queryTitle, targetSeason, episodeNumber, signals)
        if (narrowed.size == 1) {
            val only = narrowed.single()
            val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
            return BangumiSelectionResult(only, conflict = false, topScore = s, margin = s, rankedTopTwo = listOf(only))
        }
        return rankMultipleCandidates(narrowed, queryTitle, targetSeason, episodeNumber, signals)
    }

    private fun filterPlausibleCandidates(
        valid: List<BangumiCandidate>,
        referenceTitles: List<String>,
        signals: MediaIdentitySignals?,
        targetSeason: Int?,
    ): List<BangumiCandidate>? {
        if (referenceTitles.isEmpty()) return valid
        val matched = valid.filter { cand -> isTitlePlausibleForReferences(cand, referenceTitles) }
        if (matched.isEmpty()) return null
        return if (signals != null || targetSeason != null) matched else valid
    }

    private fun evaluateSingleCandidate(
        only: BangumiCandidate,
        referenceTitles: List<String>,
        queryTitle: String,
        targetSeason: Int?,
        episodeNumber: Int?,
        signals: MediaIdentitySignals?,
    ): BangumiSelectionResult {
        val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
        val hasDirectOverlap = referenceTitles.any { ref ->
            hasTitleOverlap(ref, only.title) || (!only.originalTitle.isNullOrBlank() && hasTitleOverlap(ref, only.originalTitle))
        }
        val hasCorroboration = only.platform != null ||
            only.episodeCount != null ||
            only.ratingTotal != null ||
            !only.date.isNullOrBlank() ||
            signals?.seasonHint != null ||
            signals?.episodeHint != null ||
            signals?.yearHint != null
        val lowConfidenceSingle = referenceTitles.isNotEmpty() && !hasDirectOverlap && !hasCorroboration && s < 10
        return BangumiSelectionResult(
            chosen = only,
            conflict = lowConfidenceSingle,
            topScore = s,
            margin = s,
            rankedTopTwo = listOf(only),
        )
    }

    private fun narrowCandidatesBySeasonTitleAndLength(
        plausible: List<BangumiCandidate>,
        queryTitle: String,
        targetSeason: Int?,
        episodeNumber: Int?,
        signals: MediaIdentitySignals?,
    ): List<BangumiCandidate> {
        val seasonFiltered = if (targetSeason != null) {
            if (targetSeason == 1) {
                val s1Pool = plausible.filter {
                    val s = extractCandidateSeason(it)
                    s == null || s == 1
                }
                if (s1Pool.size == 1) return s1Pool
                s1Pool.ifEmpty { plausible }
            } else {
                val exactSeason = plausible.filter { extractCandidateSeason(it) == targetSeason }
                when {
                    exactSeason.size == 1 -> return exactSeason
                    exactSeason.isNotEmpty() -> exactSeason
                    else -> plausible
                }
            }
        } else {
            plausible
        }

        val normQuery = normalizeTitle(queryTitle)
        val exactTitleMatches = seasonFiltered.filter { c ->
            normalizeTitle(c.title) == normQuery || c.originalTitle?.let(::normalizeTitle) == normQuery
        }
        if (exactTitleMatches.size == 1) return exactTitleMatches

        val pool = exactTitleMatches.ifEmpty { seasonFiltered }
        return if (episodeNumber != null && episodeNumber > 1 && signals?.mediaFormHint != MediaFormHint.MOVIE) {
            pool.filter { c -> c.episodeCount == null || c.episodeCount == 0 || c.episodeCount >= episodeNumber }
                .ifEmpty { pool }
        } else {
            pool
        }
    }

    private fun rankMultipleCandidates(
        pool: List<BangumiCandidate>,
        queryTitle: String,
        targetSeason: Int?,
        episodeNumber: Int?,
        signals: MediaIdentitySignals?,
    ): BangumiSelectionResult {
        val scored = pool.map { c ->
            c to scoreCandidate(c, queryTitle, targetSeason, episodeNumber, signals)
        }.sortedByDescending { it.second }
        val top = scored[0]
        val second = scored[1]
        val margin = top.second - second.second
        val hasRichMetadata = signals != null ||
            top.first.platform != null || top.first.ratingTotal != null ||
            second.first.platform != null || second.first.ratingTotal != null
        val isDecisive = hasRichMetadata && margin >= DECISIVE_SCORE_MARGIN
        return BangumiSelectionResult(
            chosen = top.first,
            conflict = !isDecisive,
            topScore = top.second,
            margin = margin,
            rankedTopTwo = listOf(top.first, second.first),
        )
    }

    private fun scoreCandidate(
        candidate: BangumiCandidate,
        queryTitle: String,
        targetSeason: Int?,
        episodeNumber: Int?,
        signals: MediaIdentitySignals?,
    ): Int {
        var score = 0
        val normQuery = normalizeTitle(queryTitle)
        val titleNorm = normalizeTitle(candidate.title)
        val origNorm = candidate.originalTitle?.let(::normalizeTitle).orEmpty()

        // 维度 1：繁简折叠标题重合度
        score += when {
            normQuery.isNotEmpty() && (titleNorm == normQuery || origNorm == normQuery) -> 100
            normQuery.isNotEmpty() && (titleNorm.contains(normQuery) || origNorm.contains(normQuery)) -> 50
            normQuery.isNotEmpty() && (normQuery.contains(titleNorm) && titleNorm.length >= 2) -> 35
            else -> (charOverlapRatio(normQuery, titleNorm) * 35.0).roundToInt()
        }

        // 维度 2：篇章副标题 + 季标 + 最终季 + 分部
        val arc = signals?.arcSubtitle?.let(::normalizeTitle)?.takeIf { it.isNotEmpty() }
        if (arc != null && (titleNorm.contains(arc) || origNorm.contains(arc))) score += 65
        if (signals?.isFinalSeason == true) {
            val folded = MediaIdentityParser.foldCjkVariants(candidate.title + " " + candidate.originalTitle.orEmpty()).lowercase()
            if (BangumiCjkLexicon.isFinalSeasonFoldedText(folded)) score += 75
        }
        if (targetSeason != null) {
            val explicit = extractCandidateSeason(candidate)
            if (explicit == targetSeason) score += 80
            else if (targetSeason == 1 && explicit == null) score += 30
            else if (explicit != null && explicit != targetSeason) score -= 45
        }
        val targetPart = signals?.partHint
        if (targetPart != null) {
            val candPart = extractCandidatePart(candidate)
            when {
                candPart == targetPart -> score += 65
                targetPart == 1 && candPart == null -> score += 20
                candPart != null && candPart != targetPart -> score -= 40
            }
        }

        // 维度 3：platform 作品形态与同目录容量一致性
        val platform = candidate.platform?.trim().orEmpty()
        val wantMovie = signals?.mediaFormHint == MediaFormHint.MOVIE
        val wantOva = signals?.mediaFormHint == MediaFormHint.OVA
        val wantTv = signals?.mediaFormHint == MediaFormHint.TV ||
            (signals != null && signals.regularSiblingCount >= 3 && !wantMovie && !wantOva) ||
            ((episodeNumber ?: 0) >= 2 && !wantMovie && !wantOva) ||
            (signals != null && signals.categoryHint == MediaCategoryHint.REAL &&
                !wantMovie && !wantOva && (signals.seasonHint != null || episodeNumber != null))
        if (platform.isNotEmpty()) {
            when {
                wantMovie && platform in MOVIE_PLATFORMS -> score += 50
                wantMovie && platform in TV_SERIES_PLATFORMS -> score -= 25
                wantOva && platform == "OVA" -> score += 45
                wantTv && platform in TV_SERIES_PLATFORMS -> score += 25
                wantTv && platform in MOVIE_PLATFORMS -> score -= 45
            }
        } else if (wantMovie) {
            val foldedTitle = MediaIdentityParser.foldCjkVariants(candidate.title)
            if (foldedTitle.contains(BangumiCjkLexicon.MOVIE_TERM_SC) || foldedTitle.contains("Movie", ignoreCase = true)) {
                score += 35
            }
        }

        // 维度 4：集数容量
        val epCount = candidate.episodeCount ?: 0
        if (epCount > 1) {
            score += 10
            if (episodeNumber != null && episodeNumber > 1 && epCount >= episodeNumber) score += 10
        } else if (wantMovie && epCount == 1) {
            score += 10
        }

        // 维度 5：年份邻近度
        val targetYear = signals?.yearHint
        val candYear = candidate.date?.take(4)?.toIntOrNull()
        if (targetYear != null && candYear != null) {
            val diff = abs(targetYear - candYear)
            score += when {
                diff == 0 -> 25
                diff == 1 -> 12
                diff > 3 -> -15
                else -> 0
            }
        }

        // 维度 6：ratingTotal 温和热度平局打破
        val ratingTotal = candidate.ratingTotal
        if (ratingTotal != null && ratingTotal > 0) {
            score += (log10(ratingTotal.toDouble() + 1.0) * 3.0).roundToInt().coerceIn(0, 12)
        }
        return score
    }

    internal fun extractCandidateSeason(c: BangumiCandidate): Int? =
        MediaIdentityParser.extractExplicitSeason(c.title)
            ?: c.originalTitle?.let(MediaIdentityParser::extractExplicitSeason)

    internal fun extractCandidatePart(c: BangumiCandidate): Int? {
        fun parseRaw(raw: String?): Int? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val m = CANDIDATE_PART_REGEX.find(s)
            if (m != null) {
                val tok = m.groupValues[1].ifEmpty { m.groupValues[2] }.uppercase()
                return BangumiCjkLexicon.parsePartToken(tok)
            }
            if (CANDIDATE_PART2_TEXT_REGEX.containsMatchIn(s)) return 2
            if (CANDIDATE_PART1_TEXT_REGEX.containsMatchIn(s)) return 1
            return null
        }
        return parseRaw(c.title) ?: parseRaw(c.originalTitle)
    }

    internal fun computeAutoCacheTtlMillis(
        airDate: String?,
        conflict: Boolean,
        nowMs: Long = currentTimeMillis(),
    ): Long {
        if (conflict) return BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS
        val airedMs = parseIsoDateApproxMillis(airDate) ?: return BangumiAttributionCacheRepository.DEFAULT_AUTO_TTL_MS
        val ageMs = nowMs - airedMs
        return if (ageMs < NEW_ANIME_WINDOW_MS) {
            BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS
        } else {
            BangumiAttributionCacheRepository.DEFAULT_AUTO_TTL_MS
        }
    }

    private fun parseIsoDateApproxMillis(raw: String?): Long? {
        val s = raw?.trim()?.takeIf { it.length >= 10 } ?: return null
        val year = s.substring(0, 4).toIntOrNull() ?: return null
        val month = s.substring(5, 7).toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        val day = s.substring(8, 10).toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        return runCatching {
            java.time.LocalDate.of(year, month, day)
                .atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    internal fun isNoiseVideoQuery(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        if (NOISE_VIDEO_QUERY_REGEX.matches(trimmed)) return true
        val norm = normalizeTitle(trimmed)
        return norm.isEmpty() || norm.all { it.isDigit() }
    }

    private fun isTitlePlausibleForReferences(candidate: BangumiCandidate, references: List<String>): Boolean {
        for (ref in references) {
            if (isNoiseVideoQuery(ref)) continue
            if (hasTitleOverlap(ref, candidate.title)) return true
            if (!candidate.originalTitle.isNullOrBlank() && hasTitleOverlap(ref, candidate.originalTitle)) return true
            val normRef = normalizeTitle(ref)
            if (normRef.isNotEmpty() && normRef.all { it in 'a'..'z' || it in '0'..'9' }) return true
        }
        return candidate.title.any { it in '\u3040'..'\u30FF' } &&
            (candidate.originalTitle == null || candidate.title == candidate.originalTitle)
    }

    internal fun hasTitleOverlap(a: String, b: String): Boolean {
        val na = normalizeTitle(a)
        val nb = normalizeTitle(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb || na.contains(nb) || nb.contains(na)) return true
        return charOverlapRatio(na, nb) >= 0.34
    }

    private fun charOverlapRatio(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val setA = a.toSet()
        val setB = b.toSet()
        val common = setA.count { it in setB }
        return common.toDouble() / minOf(setA.size, setB.size).toDouble()
    }

    internal fun normalizeTitle(raw: String): String = MediaIdentityParser.normalizeForMatch(raw)
}
