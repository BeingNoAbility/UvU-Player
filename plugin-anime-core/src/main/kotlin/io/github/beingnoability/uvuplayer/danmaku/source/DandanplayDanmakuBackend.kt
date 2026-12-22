package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.domain.CrossSourceHintKeys
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuAutoMatchRequest
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuBackendError
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuBackendMatchOutcome
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuEpisodeCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuMatchedEpisode
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSourceBackend
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.plugin.internal.runPluginCatching

/**
 * 弹弹play（Dandanplay）弹幕后端实现，完整封装 [DandanplayApi]、[DanmakuMatcher] 与错误分级，
 * 使上层会话与 UI 仅依赖平台无关的 [DanmakuSourceBackend] 契约。
 */
class DandanplayDanmakuBackend(
    private val api: DandanplayApi,
    private val matchConfig: DanmakuMatchConfig,
    override val displayName: String = "Dandanplay",
) : DanmakuSourceBackend {

    override val providerId: String = DEFAULT_DANMAKU_PROVIDER_ID
    override val isConfigured: Boolean = true

    private val sourceProvider = DandanplaySourceProvider(api)
    private val matcher = DanmakuMatcher(api, sourceProvider)

    override suspend fun autoMatch(request: DanmakuAutoMatchRequest): DanmakuBackendMatchOutcome {
        val databaseTmdbId = request.externalIds["tmdb"]?.toLongOrNull()?.takeIf { it > 0L }
        val databaseBangumiSubjectId = request.externalIds["bangumi"]?.toLongOrNull()?.takeIf { it > 0L }
        val attempt = runPluginCatching {
            matcher.match(
                fileName = request.fileName,
                urlOrPath = request.urlOrPath,
                config = matchConfig,
                hashProvider = request.hashProvider,
                databaseTmdbId = databaseTmdbId,
                seasonHint = request.seasonHint,
                episodeHint = request.episodeHint,
                episodeOrdinalHint = request.episodeOrdinalHint,
                bangumiEpisodeOffset = request.episodeOffsetHint,
                databaseBangumiSubjectId = databaseBangumiSubjectId,
                seriesTitleHint = request.seriesTitleHint,
                signals = request.signals,
            )
        }
        val err = attempt.exceptionOrNull()?.let(::classifyError)
        val res = attempt.getOrNull() ?: return DanmakuBackendMatchOutcome(matched = null, error = err)
        return DanmakuBackendMatchOutcome(
            matched = DanmakuMatchedEpisode(
                providerId = providerId,
                episodeId = res.episodeId.toString(),
                seriesId = res.animeId.toString(),
                seriesTitle = res.animeTitle,
                episodeTitle = res.episodeTitle,
                shiftSec = res.shift,
                matchMethod = res.matchMethod,
                ambiguous = res.ambiguous,
                crossSourceHints = buildMap {
                    if (res.animeTitle.isNotBlank()) put(CrossSourceHintKeys.SERIES_TITLE, res.animeTitle)
                },
            ),
            error = null,
        )
    }

    override suspend fun matchFromFolderBinding(
        binding: FolderDanmakuBinding,
        request: DanmakuAutoMatchRequest,
    ): DanmakuBackendMatchOutcome {
        if (binding.providerId != providerId) return DanmakuBackendMatchOutcome()
        val animeId = binding.seriesId.toLongOrNull()?.takeIf { it > 0L } ?: return DanmakuBackendMatchOutcome()
        val bgmRes = runPluginCatching { api.bangumi(animeId).bangumi }
        val bgm = bgmRes.getOrNull()
            ?: return DanmakuBackendMatchOutcome(error = bgmRes.exceptionOrNull()?.let(::classifyError))
        val signals = request.signals
        val located = matcher.locateEpisode(
            episodes = bgm.episodes,
            fileName = request.fileName,
            episodeHint = request.episodeHint,
            bangumiEpisodeOffset = binding.episodeOffset.toLong(),
            allowFileNameFallback = binding.episodeOffset == 0,
            siblingMinEpisode = signals?.siblingMinEpisode,
            isSpecial = signals?.isSpecial == true,
            specialIndex = signals?.specialIndex,
            episodeDecimalHint = signals?.episodeDecimalHint,
            strictOffset = binding.episodeOffset != 0,
        ) ?: return DanmakuBackendMatchOutcome()
        val method = if (binding.manual) DanmakuMatchMethod.MANUAL else DanmakuMatchMethod.DANDANPLAY_DATABASE
        return DanmakuBackendMatchOutcome(
            matched = DanmakuMatchedEpisode(
                providerId = providerId,
                episodeId = located.episodeId.toString(),
                seriesId = bgm.animeId.toString(),
                seriesTitle = bgm.animeTitle,
                episodeTitle = located.episodeTitle,
                shiftSec = 0,
                matchMethod = method,
                ambiguous = false,
                crossSourceHints = buildMap {
                    if (bgm.animeTitle.isNotBlank()) put(CrossSourceHintKeys.SERIES_TITLE, bgm.animeTitle)
                    bgm.bangumiUrl?.takeIf { it.isNotBlank() }?.let { put(CrossSourceHintKeys.BANGUMI_URL, it) }
                },
            ),
        )
    }

    override suspend fun matchFromExternalHints(
        request: DanmakuAutoMatchRequest,
    ): DanmakuBackendMatchOutcome {
        val bgmSubjectId = request.externalHints[CrossSourceHintKeys.BANGUMI_SUBJECT_ID]
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
        val hintTitle = request.externalHints[CrossSourceHintKeys.SERIES_TITLE]?.takeIf { it.isNotBlank() }
        if (bgmSubjectId == null && hintTitle == null) return DanmakuBackendMatchOutcome()
        val signals = request.signals
        val attempt = runPluginCatching {
            val bySubject = bgmSubjectId?.let { subjectId ->
                matcher.matchByBangumiSubject(
                    subjectId = subjectId,
                    fileName = request.fileName,
                    seriesTitleHint = hintTitle,
                    season = request.seasonHint,
                    episodeHint = request.episodeHint,
                    bangumiEpisodeOffset = request.episodeOffsetHint,
                    isSpecial = signals?.isSpecial == true,
                    specialIndex = signals?.specialIndex,
                    episodeDecimalHint = signals?.episodeDecimalHint,
                )
            }
            bySubject ?: hintTitle?.let { officialTitle ->
                matcher.matchByFileName(
                    fileName = request.fileName,
                    seasonHint = request.seasonHint,
                    episodeHint = request.episodeHint,
                    bangumiEpisodeOffset = request.episodeOffsetHint,
                    seriesTitleHint = officialTitle,
                    signals = signals,
                )
            }
        }
        val err = attempt.exceptionOrNull()?.let(::classifyError)
        val res = attempt.getOrNull() ?: return DanmakuBackendMatchOutcome(error = err)
        return DanmakuBackendMatchOutcome(
            matched = DanmakuMatchedEpisode(
                providerId = providerId,
                episodeId = res.episodeId.toString(),
                seriesId = res.animeId.toString(),
                seriesTitle = res.animeTitle,
                episodeTitle = res.episodeTitle,
                shiftSec = res.shift,
                matchMethod = res.matchMethod,
                ambiguous = res.ambiguous,
            ),
        )
    }

    override suspend fun fetchDanmaku(episodeId: String): Result<List<DanmakuEntry>> {
        val numericId = episodeId.toLongOrNull()?.takeIf { it > 0L }
            ?: return Result.success(emptyList())
        return runPluginCatching { sourceProvider.fetchOrThrow(numericId) }
    }

    override suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>> =
        runPluginCatching {
            api.searchAnime(keyword).animes.map { anime ->
                DanmakuSeriesCandidate(
                    seriesId = anime.animeId.toString(),
                    title = anime.animeTitle,
                    typeLabel = anime.typeDescription?.takeIf { it.isNotBlank() },
                )
            }
        }

    override suspend fun listEpisodes(seriesId: String): Result<List<DanmakuEpisodeCandidate>> {
        val numericId = seriesId.toLongOrNull()?.takeIf { it > 0L }
            ?: return Result.success(emptyList())
        return runPluginCatching {
            api.bangumi(numericId).bangumi?.episodes.orEmpty().map { ep ->
                DanmakuEpisodeCandidate(
                    episodeId = ep.episodeId.toString(),
                    episodeNumber = ep.episodeNumber?.takeIf { it.isNotBlank() },
                    title = ep.episodeTitle,
                )
            }
        }
    }

    override suspend fun resolveCrossSourceHints(seriesId: String): Map<String, String> {
        val numericId = seriesId.toLongOrNull()?.takeIf { it > 0L } ?: return emptyMap()
        val bgm = runPluginCatching { api.bangumi(numericId).bangumi }.getOrNull() ?: return emptyMap()
        return buildMap {
            if (bgm.animeTitle.isNotBlank()) put(CrossSourceHintKeys.SERIES_TITLE, bgm.animeTitle)
            bgm.bangumiUrl?.takeIf { it.isNotBlank() }?.let { put(CrossSourceHintKeys.BANGUMI_URL, it) }
        }
    }

    override fun classifyError(t: Throwable?): DanmakuBackendError? {
        if (t == null) return null
        return when (t) {
            is DandanplayHttpException -> when (t.statusCode) {
                429 -> DanmakuBackendError.RateLimited(t.retryAfterSeconds)
                401, 403 -> DanmakuBackendError.AuthError("HTTP ${t.statusCode}")
                else -> DanmakuBackendError.NetworkError("HTTP ${t.statusCode}")
            }
            else -> DanmakuBackendError.NetworkError(t.message ?: "Network error")
        }
    }
}
