package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * 结构化独立 Bangumi 归因引擎：
 * 1) Tier-1 确定性锚点：单集手动覆盖 → 安全作用域目录共识缓存（含形态/标题/集号溢出护栏）→ 外部元数据 ID → Dandanplay `bangumiUrl` 精确直桥
 * 2) 有界多查询（<=3 次，总预算 <=8 次 Bangumi 请求，遇 429 熔断短冷却）+ 服务端 `filter.type`
 * 3) 6 维复合置信度评分（繁简折叠、篇章副标题、季标/最终季、platform 形态与同目录容量、年份、温和热度平局打破、低置信度拒绑）
 * 4) 官方 `/v0/subjects/{id}/subjects` 续集关系图游走（<=4 跳，GATEWAY 模式优雅跳过）+ Top-2 并发 `/episodes` 核验
 * 5) 三段精准集号坐标映射（精确 `ep` → 精确累计 `sort` → 同目录相对序号归一化 + 单集剧场版兜底）
 */
class StandaloneBangumiAttributionResolver(
    private val catalog: BangumiCatalog,
    private val commentProvider: BangumiCommentProviderContract? = null,
    private val cacheRepository: BangumiAttributionCacheRepository = BangumiAttributionCacheRepository(),
    private val monotonicClockMs: () -> Long = defaultMonotonicClockMs,
    private val softTimeBudgetMs: Long = DEFAULT_SOFT_TIME_BUDGET_MS,
    private val hardTimeBudgetMs: Long = DEFAULT_HARD_TIME_BUDGET_MS,
) {
    private inner class HttpBudget(private val maxCalls: Int = MAX_HTTP_BUDGET) {
        private val startedAtMs: Long = monotonicClockMs()
        var used: Int = 0
            private set
        var rateLimited: Boolean = false
            private set
        var bothPathsUnavailable: Boolean = false
            private set

        fun elapsedMs(): Long = (monotonicClockMs() - startedAtMs).coerceAtLeast(0L)

        fun isSoftTimeExhausted(): Boolean = elapsedMs() >= softTimeBudgetMs

        fun isHardTimeExhausted(): Boolean = elapsedMs() >= hardTimeBudgetMs

        fun remainingHardBudgetMs(): Long = (hardTimeBudgetMs - elapsedMs()).coerceAtLeast(0L)

        /** 将在途网络调用限制在剩余硬墙钟预算内；返回 null 表示硬预算耗尽（绝不吞外层协程取消）。 */
        suspend fun <T> bounded(block: suspend () -> T): T? {
            val remaining = remainingHardBudgetMs()
            if (remaining <= 0L) return null
            return withTimeoutOrNull(remaining) { block() }
        }

        fun canSpend(): Boolean = !rateLimited && !bothPathsUnavailable && used < maxCalls && !isHardTimeExhausted()

        fun spend(): Boolean {
            if (!canSpend()) return false
            used++
            return true
        }

        fun markRateLimitedIfNeeded(t: Throwable?) {
            if (t is BangumiRateLimitException ||
                (t is BangumiGatewayHttpException && t.statusCode == 429) ||
                (t is BangumiCommentApiException && t.statusCode == 429)
            ) {
                rateLimited = true
            }
            if (t is BangumiBothPathsUnavailableException) {
                bothPathsUnavailable = true
            }
        }
    }

    private data class ResolveContext(
        val signals: MediaIdentitySignals?,
        val siblingMinEp: Int?,
        val episodeNumber: Int?,
        val episodeSpec: BangumiEpisodeLocateSpec,
        val fallbackSortValue: Double?,
        val targetSeason: Int?,
        val allowedTypes: List<Int>,
    )

    private sealed interface UrlBridgeOutcome {
        data class Matched(val result: StandaloneAttributionResult) : UrlBridgeOutcome
        data object TypeMismatch : UrlBridgeOutcome
        data object NotApplicable : UrlBridgeOutcome
    }

    private data class SearchBatchOutcome(
        val primaryQuery: String,
        val allCandidates: List<BangumiCandidate>,
        val bestSelection: BangumiSelectionResult,
    )

    private data class RefinedCandidateSelection(
        val chosen: BangumiCandidate?,
        val conflict: Boolean,
        val preloadedEpisodes: Pair<Long, List<BangumiEpisodeRef>>?,
    )

    suspend fun resolve(request: StandaloneAttributionRequest): StandaloneAttributionResult {
        val budget = HttpBudget()
        val ctx = buildResolveContext(request)

        resolveManualOrExternalAnchor(request, ctx, budget)?.let { return it }
        resolveFromFolderCache(request, ctx, budget)?.let { return it }

        var dandanTitle = request.dandanAnimeTitle?.trim()?.takeIf { it.isNotEmpty() }
        when (val bridge = resolveFromExternalUrlBridge(request, ctx, dandanTitle, budget)) {
            is UrlBridgeOutcome.Matched -> return bridge.result
            UrlBridgeOutcome.TypeMismatch -> dandanTitle = null
            UrlBridgeOutcome.NotApplicable -> Unit
        }

        val searchQueries = buildSearchQueries(request, ctx, dandanTitle)
        if (searchQueries.isEmpty()) {
            return StandaloneAttributionResult(
                subjectId = null,
                episodeId = null,
                episodeSort = ctx.episodeNumber?.toDouble(),
                episodeTitle = null,
                animeTitle = null,
                source = BangumiAttributionSource.BANGUMI_SEARCH,
                conflict = false,
                candidates = emptyList(),
            )
        }
        val searchOutcome = executeBoundedSearch(searchQueries, ctx, budget)
        val refined = refineSelectionWithEpisodesAndSequels(searchOutcome.bestSelection, ctx, budget)
        return commitSearchResult(request, ctx, searchOutcome, refined, dandanTitle, budget)
    }

    private fun buildResolveContext(request: StandaloneAttributionRequest): ResolveContext {
        val signals = request.signals
        val siblingMinEp = signals?.siblingMinEpisode
        val fileSpecial = if (signals == null) EpisodeNumberExtractor.extractSpecialInfo(request.fileName) else null
        val isSpecial = signals?.isSpecial ?: (fileSpecial != null)
        val specialIndex = if (signals != null) signals.specialIndex else fileSpecial?.index
        val episodeDecimalHint = if (isSpecial) {
            null
        } else {
            signals?.episodeDecimalHint ?: EpisodeNumberExtractor.extractFractionalEpisode(request.fileName)
        }
        val rawEpisodeNumber = if (isSpecial || episodeDecimalHint != null) {
            null
        } else {
            (request.episodeHint ?: signals?.episodeHint ?: EpisodeNumberExtractor.extractEpisode(request.fileName))
                ?.takeIf { it >= 0 }
        }
        val allowZero = rawEpisodeNumber == 0
        val episodeNumber = rawEpisodeNumber?.takeIf { it > 0 }
        val targetSeason = request.seasonHint?.takeIf { it > 0 }
            ?: signals?.seasonHint?.takeIf { it > 0 }
            ?: request.dandanAnimeTitle?.let(MediaIdentityParser::extractExplicitSeason)
            ?: EpisodeNumberExtractor.extractSeason(request.fileName)
        val allowedTypes = signals?.categoryHint?.primaryBangumiTypes() ?: listOf(BANGUMI_ANIME_TYPE)
        val episodeSpec = BangumiEpisodeLocateSpec(
            episodeNumber = rawEpisodeNumber,
            allowCumulativeSortFallback = true,
            siblingMinEpisode = siblingMinEp,
            allowZero = allowZero,
            isSpecial = isSpecial,
            specialIndex = specialIndex,
            episodeDecimalHint = episodeDecimalHint,
        )
        return ResolveContext(
            signals = signals,
            siblingMinEp = siblingMinEp,
            episodeNumber = episodeNumber,
            episodeSpec = episodeSpec,
            fallbackSortValue = episodeDecimalHint ?: rawEpisodeNumber?.toDouble(),
            targetSeason = targetSeason,
            allowedTypes = allowedTypes,
        )
    }

    private suspend fun resolveManualOrExternalAnchor(
        request: StandaloneAttributionRequest,
        ctx: ResolveContext,
        budget: HttpBudget,
    ): StandaloneAttributionResult? {
        request.manualSubjectId?.takeIf { it > 0L }?.let { manualId ->
            val subject = fetchSubjectWithBudget(manualId, budget)
            val (mapped, epConflict) = resolveEpisode(manualId, ctx.episodeSpec, budget)
            val folderKey = request.folderCacheKey
            if (folderKey != null && canWriteFolderCache(folderKey, ctx.signals, inferMediaForm(subject, ctx.signals), manual = true)) {
                cacheRepository.saveFolder(
                    FolderConsensusSaveRequest(
                        folderCacheKey = folderKey,
                        subjectId = manualId,
                        animeTitle = subject?.title.orEmpty(),
                        mediaForm = inferMediaForm(subject, ctx.signals),
                        dandanAnimeId = request.dandanAnimeId ?: 0L,
                        sampleFileTitle = extractSampleFileTitle(ctx.signals),
                        manual = true,
                        subjectType = subject?.type,
                    ),
                )
            }
            return StandaloneAttributionResult(
                subjectId = manualId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: ctx.fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = subject?.title ?: request.dandanAnimeTitle,
                source = BangumiAttributionSource.MANUAL_OVERRIDE,
                conflict = epConflict,
                candidates = listOfNotNull(subject),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }

        // 外部插件元数据 ID：绝不写入 manual=true 强制锁定缓存
        request.externalSubjectId?.takeIf { it > 0L }?.let { externalId ->
            val subject = fetchSubjectWithBudget(externalId, budget)
            val (mapped, epConflict) = resolveEpisode(externalId, ctx.episodeSpec, budget)
            return StandaloneAttributionResult(
                subjectId = externalId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: ctx.fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = subject?.title ?: request.dandanAnimeTitle,
                source = BangumiAttributionSource.EXTERNAL_METADATA,
                conflict = epConflict,
                candidates = listOfNotNull(subject),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }
        return null
    }

    private suspend fun resolveFromFolderCache(
        request: StandaloneAttributionRequest,
        ctx: ResolveContext,
        budget: HttpBudget,
    ): StandaloneAttributionResult? {
        val folderKey = request.folderCacheKey?.takeIf { it.isNotBlank() } ?: return null
        val signals = ctx.signals ?: return null
        if (signals.isGenericFolder || signals.isHeterogeneousFolder) return null
        val folderCached = cacheRepository.loadFolder(folderKey) ?: return null
        if (folderCached.subjectId <= 0L || !shouldUseFolderConsensusEntry(folderCached, signals)) return null
        val folderCompatible = folderCached.manual || isAutoCacheTypeCompatible(
            cachedSubjectType = folderCached.subjectType,
            allowedTypes = ctx.allowedTypes,
            onEvict = { cacheRepository.clearFolder(folderKey) },
        )
        if (!folderCompatible) return null

        val (mapped, epConflict) = resolveEpisode(folderCached.subjectId, ctx.episodeSpec, budget)
        if (mapped != null || ctx.episodeNumber == null || commentProvider == null) {
            return StandaloneAttributionResult(
                subjectId = folderCached.subjectId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: ctx.fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = folderCached.animeTitle.ifBlank { request.dandanAnimeTitle },
                source = BangumiAttributionSource.LOCAL_CACHE,
                conflict = epConflict,
                candidates = emptyList(),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }
        val walked = walkSequelsForEpisode(folderCached.subjectId, ctx.episodeNumber, ctx.siblingMinEp, signals.mediaFormHint, budget)
            ?: return null
        val (walkedSubject, walkedEp) = walked
        return StandaloneAttributionResult(
            subjectId = walkedSubject.subjectId,
            episodeId = walkedEp.id,
            episodeSort = walkedEp.episodeNumber ?: walkedEp.sort,
            episodeTitle = walkedEp.title,
            animeTitle = walkedSubject.title,
            source = BangumiAttributionSource.LOCAL_CACHE,
            conflict = false,
            candidates = listOf(walkedSubject),
        )
    }

    private suspend fun resolveFromExternalUrlBridge(
        request: StandaloneAttributionRequest,
        ctx: ResolveContext,
        dandanTitle: String?,
        budget: HttpBudget,
    ): UrlBridgeOutcome {
        val bridgedSubjectId = extractBangumiSubjectIdFromUrl(request.dandanBangumiUrl) ?: return UrlBridgeOutcome.NotApplicable
        val subject = fetchSubjectWithBudget(bridgedSubjectId, budget)
        // 强类型护栏：电视剧(type=6)目录绝不误桥接至弹弹play 动画条目(type=2)或未证实类型的直桥 ID
        val bridgeTypeMismatch = if (BANGUMI_ANIME_TYPE !in ctx.allowedTypes) {
            subject?.type == null || subject.type !in ctx.allowedTypes
        } else {
            subject?.type != null && subject.type !in ctx.allowedTypes
        }
        if (bridgeTypeMismatch) return UrlBridgeOutcome.TypeMismatch

        val (mapped, epConflict) = resolveEpisode(bridgedSubjectId, ctx.episodeSpec, budget)
        val resolvedTitle = subject?.title ?: dandanTitle
        val autoTtl = BangumiCandidateScoring.computeAutoCacheTtlMillis(subject?.date, conflict = epConflict)
        val folderKey = request.folderCacheKey
        if (folderKey != null && canWriteFolderCache(folderKey, ctx.signals, inferMediaForm(subject, ctx.signals), manual = false)) {
            cacheRepository.saveFolder(
                FolderConsensusSaveRequest(
                    folderCacheKey = folderKey,
                    subjectId = bridgedSubjectId,
                    animeTitle = resolvedTitle.orEmpty(),
                    mediaForm = inferMediaForm(subject, ctx.signals),
                    dandanAnimeId = request.dandanAnimeId ?: 0L,
                    sampleFileTitle = extractSampleFileTitle(ctx.signals),
                    manual = false,
                    subjectType = subject?.type,
                    ttlMillis = autoTtl,
                ),
            )
        }
        return UrlBridgeOutcome.Matched(
            StandaloneAttributionResult(
                subjectId = bridgedSubjectId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: ctx.fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = resolvedTitle,
                source = BangumiAttributionSource.DANDAN_BRIDGE,
                conflict = epConflict,
                candidates = listOfNotNull(subject),
                subjectConflict = false,
                episodeConflict = epConflict,
            ),
        )
    }

    private fun buildSearchQueries(
        request: StandaloneAttributionRequest,
        ctx: ResolveContext,
        dandanTitle: String?,
    ): List<String> = buildList {
        dandanTitle?.let(::add)
        ctx.signals?.queryCandidates?.forEach(::add)
        if (isEmpty()) {
            MediaIdentityParser.cleanSearchKeyword(request.fileName).takeIf { it.isNotBlank() }?.let(::add)
        }
    }.map(String::trim)
        .filter { it.isNotEmpty() && !BangumiCandidateScoring.isNoiseVideoQuery(it) }
        .distinct()
        .take(MAX_SEARCH_QUERIES)

    private suspend fun executeBoundedSearch(
        searchQueries: List<String>,
        ctx: ResolveContext,
        budget: HttpBudget,
    ): SearchBatchOutcome {
        val mergedById = linkedMapOf<Long, BangumiCandidate>()
        val primaryQuery = searchQueries.first()
        var bestSelection = BangumiSelectionResult(null, conflict = false)
        var hadSuccessfulSearch = false
        var lastSearchError: Throwable? = null

        for (query in searchQueries) {
            if (mergedById.isNotEmpty() && budget.isSoftTimeExhausted()) break
            if (!budget.spend()) break
            val res = if (mergedById.isNotEmpty()) {
                budget.bounded { runSourceCatching { catalog.search(query, limit = 20, types = ctx.allowedTypes) } }
                    ?: break
            } else {
                runSourceCatching { catalog.search(query, limit = 20, types = ctx.allowedTypes) }
            }
            if (res.isSuccess) {
                hadSuccessfulSearch = true
            } else {
                lastSearchError = res.exceptionOrNull()
                budget.markRateLimitedIfNeeded(lastSearchError)
            }
            val found = res.getOrDefault(emptyList())
                .filter { it.subjectId > 0L && (it.type == null || it.type in ctx.allowedTypes) }
            for (cand in found) mergedById.putIfAbsent(cand.subjectId, cand)
            if (mergedById.isNotEmpty()) {
                bestSelection = BangumiCandidateScoring.disambiguateCandidates(
                    candidates = mergedById.values.toList(),
                    queryTitle = primaryQuery,
                    targetSeason = ctx.targetSeason,
                    episodeNumber = ctx.episodeNumber,
                    signals = ctx.signals,
                    allowedTypes = ctx.allowedTypes,
                )
                if (bestSelection.chosen != null && !bestSelection.conflict &&
                    bestSelection.topScore >= EARLY_STOP_SCORE && bestSelection.margin >= EARLY_STOP_MARGIN
                ) {
                    break
                }
                if (budget.isSoftTimeExhausted()) break
            }
        }

        // AUTO 目录若动画无果且非网关模式，尝试 type=6 真人剧兜底 1 次
        if (mergedById.isEmpty() && ctx.signals != null && ctx.allowedTypes == listOf(BANGUMI_ANIME_TYPE) &&
            ctx.signals.categoryHint == MediaCategoryHint.AUTO &&
            catalog.supportsRelatedSubjects && !budget.isSoftTimeExhausted() && budget.spend()
        ) {
            val realRes = runSourceCatching { catalog.search(primaryQuery, limit = 10, types = listOf(BANGUMI_REAL_TYPE)) }
            if (realRes.isSuccess) {
                hadSuccessfulSearch = true
            } else {
                lastSearchError = realRes.exceptionOrNull()
                budget.markRateLimitedIfNeeded(lastSearchError)
            }
            realRes.getOrDefault(emptyList())
                .filter { it.subjectId > 0L && it.type == BANGUMI_REAL_TYPE }
                .forEach { mergedById.putIfAbsent(it.subjectId, it) }
            if (mergedById.isNotEmpty()) {
                bestSelection = BangumiCandidateScoring.disambiguateCandidates(
                    candidates = mergedById.values.toList(),
                    queryTitle = primaryQuery,
                    targetSeason = ctx.targetSeason,
                    episodeNumber = ctx.episodeNumber,
                    signals = ctx.signals,
                    allowedTypes = listOf(BANGUMI_REAL_TYPE),
                )
            }
        }

        if (mergedById.isEmpty() && !hadSuccessfulSearch && lastSearchError != null) {
            throw lastSearchError
        }
        return SearchBatchOutcome(primaryQuery, mergedById.values.toList(), bestSelection)
    }

    private suspend fun refineSelectionWithEpisodesAndSequels(
        bestSelection: BangumiSelectionResult,
        ctx: ResolveContext,
        budget: HttpBudget,
    ): RefinedCandidateSelection {
        var chosen = bestSelection.chosen
        var conflict = bestSelection.conflict
        var preloadedEpisodes: Pair<Long, List<BangumiEpisodeRef>>? = null

        // Top-2 并发 /episodes 集号核验（仅当分差 < 60 且 ep >= 15，且软预算未耗尽）
        val epNum = ctx.episodeNumber
        if (chosen != null && commentProvider != null && epNum != null && epNum >= 15 &&
            bestSelection.rankedTopTwo.size == 2 && bestSelection.margin < 60 &&
            !budget.isSoftTimeExhausted() && budget.canSpend() && budget.spend() && budget.spend()
        ) {
            val c1 = bestSelection.rankedTopTwo[0]
            val c2 = bestSelection.rankedTopTwo[1]
            val pair = budget.bounded {
                coroutineScope {
                    val d1 = async { runSourceCatching { commentProvider.resolveEpisodes(c1.subjectId) } }
                    val d2 = async { runSourceCatching { commentProvider.resolveEpisodes(c2.subjectId) } }
                    d1.await() to d2.await()
                }
            }
            if (pair != null) {
                val (r1, r2) = pair
                budget.markRateLimitedIfNeeded(r1.exceptionOrNull())
                budget.markRateLimitedIfNeeded(r2.exceptionOrNull())
                val eps1 = r1.getOrDefault(emptyList())
                val eps2 = r2.getOrDefault(emptyList())
                val probeSpec = BangumiEpisodeLocateSpec(
                    episodeNumber = epNum,
                    allowCumulativeSortFallback = true,
                    siblingMinEpisode = ctx.siblingMinEp,
                )
                val m1 = BangumiCandidateScoring.resolveEpisodeFromList(eps1, probeSpec).first
                val m2 = BangumiCandidateScoring.resolveEpisodeFromList(eps2, probeSpec).first
                if (m1 != null && m2 == null) {
                    chosen = c1
                    conflict = false
                    preloadedEpisodes = c1.subjectId to eps1
                } else if (m2 != null && m1 == null) {
                    chosen = c2
                    conflict = false
                    preloadedEpisodes = c2.subjectId to eps2
                }
            }
        }

        // 场景 A：季号 > 1 仍落回 S1 时沿 /v0/subjects/{id}/subjects 续集游走
        val targetSeason = ctx.targetSeason
        if (chosen != null && catalog.supportsRelatedSubjects && targetSeason != null && targetSeason > 1 && !budget.isSoftTimeExhausted()) {
            val chosenSeason = BangumiCandidateScoring.extractCandidateSeason(chosen) ?: 1
            if (chosenSeason < targetSeason) {
                val hops = (targetSeason - chosenSeason).coerceAtMost(MAX_SEQUEL_HOPS)
                val walked = walkSequelsByHops(chosen.subjectId, hops, ctx.signals?.mediaFormHint ?: MediaFormHint.UNKNOWN, budget)
                if (walked != null) {
                    chosen = walked
                    conflict = false
                    preloadedEpisodes = null
                }
            }
        }
        return RefinedCandidateSelection(chosen, conflict, preloadedEpisodes)
    }

    private suspend fun commitSearchResult(
        request: StandaloneAttributionRequest,
        ctx: ResolveContext,
        searchOutcome: SearchBatchOutcome,
        refined: RefinedCandidateSelection,
        dandanTitle: String?,
        budget: HttpBudget,
    ): StandaloneAttributionResult {
        var chosen = refined.chosen
        var conflict = refined.conflict
        val preloaded = refined.preloadedEpisodes

        var (mapped, epConflict) = when {
            chosen == null || conflict -> null to false
            preloaded != null && preloaded.first == chosen.subjectId ->
                BangumiCandidateScoring.resolveEpisodeFromList(preloaded.second, ctx.episodeSpec)
            else -> resolveEpisode(chosen.subjectId, ctx.episodeSpec, budget)
        }

        // 场景 B：集号溢出当前季条目时沿 /v0/subjects/{id}/subjects 续集游走并核验 /episodes
        val epNum = ctx.episodeNumber
        if (chosen != null && !conflict && mapped == null && epNum != null && epNum > 1 &&
            !ctx.episodeSpec.isSpecial && ctx.episodeSpec.episodeDecimalHint == null &&
            catalog.supportsRelatedSubjects && !budget.isSoftTimeExhausted()
        ) {
            val walked = walkSequelsForEpisode(
                chosen.subjectId,
                epNum,
                ctx.siblingMinEp,
                ctx.signals?.mediaFormHint ?: MediaFormHint.UNKNOWN,
                budget,
            )
            if (walked != null) {
                chosen = walked.first
                mapped = walked.second
                conflict = false
                epConflict = false
            }
        }

        val source = if (dandanTitle != null) BangumiAttributionSource.DANDAN_BRIDGE else BangumiAttributionSource.BANGUMI_SEARCH
        if (chosen != null && !conflict) {
            val autoTtl = BangumiCandidateScoring.computeAutoCacheTtlMillis(chosen.date, conflict = conflict || epConflict)
            val folderKey = request.folderCacheKey
            if (folderKey != null && canWriteFolderCache(folderKey, ctx.signals, inferMediaForm(chosen, ctx.signals), manual = false)) {
                cacheRepository.saveFolder(
                    FolderConsensusSaveRequest(
                        folderCacheKey = folderKey,
                        subjectId = chosen.subjectId,
                        animeTitle = chosen.title,
                        mediaForm = inferMediaForm(chosen, ctx.signals),
                        dandanAnimeId = request.dandanAnimeId ?: 0L,
                        sampleFileTitle = extractSampleFileTitle(ctx.signals),
                        manual = false,
                        subjectType = chosen.type,
                        ttlMillis = autoTtl,
                    ),
                )
            }
        }
        return StandaloneAttributionResult(
            subjectId = chosen?.subjectId,
            episodeId = mapped?.id,
            episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: ctx.fallbackSortValue,
            episodeTitle = mapped?.title,
            animeTitle = chosen?.title ?: if (chosen != null) searchOutcome.primaryQuery else null,
            source = source,
            conflict = conflict || epConflict,
            candidates = searchOutcome.allCandidates,
            subjectConflict = conflict,
            episodeConflict = epConflict,
        )
    }

    private suspend fun fetchSubjectWithBudget(subjectId: Long, budget: HttpBudget): BangumiCandidate? {
        if (!budget.spend()) return null
        return runSourceCatching { catalog.getSubject(subjectId) }
            .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
            .getOrNull()
    }

    /** 校验非手动自动缓存条目与当前目录 `allowedTypes` 的类型一致性（零网络回填，不匹配或缺失类型立即驱逐）。 */
    private suspend fun isAutoCacheTypeCompatible(
        cachedSubjectType: Int?,
        allowedTypes: List<Int>,
        onEvict: suspend () -> Unit,
    ): Boolean {
        if (cachedSubjectType != null && cachedSubjectType > 0 && cachedSubjectType in allowedTypes) {
            return true
        }
        onEvict()
        return false
    }

    private suspend fun resolveEpisode(
        subjectId: Long,
        spec: BangumiEpisodeLocateSpec,
        budget: HttpBudget,
    ): Pair<BangumiEpisodeRef?, Boolean> {
        if (commentProvider == null) return null to false
        if (!budget.spend()) return null to false
        val res = budget.bounded { runSourceCatching { commentProvider.resolveEpisodes(subjectId) } }
            ?: return null to false
        budget.markRateLimitedIfNeeded(res.exceptionOrNull())
        return BangumiCandidateScoring.resolveEpisodeFromList(res.getOrNull().orEmpty(), spec)
    }

    private suspend fun walkSequelsByHops(
        startSubjectId: Long,
        hops: Int,
        formHint: MediaFormHint,
        budget: HttpBudget,
    ): BangumiCandidate? {
        var currentId = startSubjectId
        val visited = hashSetOf(startSubjectId)
        var lastCandidate: BangumiCandidate? = null
        repeat(hops.coerceIn(1, MAX_SEQUEL_HOPS)) {
            if (!budget.spend()) return lastCandidate
            val related = runSourceCatching { catalog.getRelatedSubjects(currentId) }
                .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
                .getOrDefault(emptyList())
            val next = pickBestSequel(related, visited, formHint) ?: return lastCandidate
            visited += next.id
            currentId = next.id
            val fetchedSubject = fetchSubjectWithBudget(next.id, budget)
            lastCandidate = fetchedSubject ?: BangumiCandidate(
                subjectId = next.id,
                title = next.displayTitle,
                originalTitle = next.name.takeIf { it.isNotBlank() && it != next.nameCn },
                type = next.type,
                sources = setOf(BangumiCandidateSource.SEQUEL_GRAPH),
            )
        }
        return lastCandidate
    }

    private suspend fun walkSequelsForEpisode(
        startSubjectId: Long,
        episodeNumber: Int,
        siblingMinEpisode: Int?,
        formHint: MediaFormHint,
        budget: HttpBudget,
    ): Pair<BangumiCandidate, BangumiEpisodeRef>? {
        if (!catalog.supportsRelatedSubjects || commentProvider == null) return null
        var currentId = startSubjectId
        val visited = hashSetOf(startSubjectId)
        val spec = BangumiEpisodeLocateSpec(
            episodeNumber = episodeNumber,
            allowCumulativeSortFallback = true,
            siblingMinEpisode = siblingMinEpisode,
        )
        repeat(MAX_SEQUEL_HOPS) {
            if (!budget.spend()) return null
            val related = runSourceCatching { catalog.getRelatedSubjects(currentId) }
                .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
                .getOrDefault(emptyList())
            val next = pickBestSequel(related, visited, formHint) ?: return null
            visited += next.id
            currentId = next.id
            val (mapped, _) = resolveEpisode(next.id, spec, budget)
            if (mapped != null) {
                val cand = BangumiCandidate(
                    subjectId = next.id,
                    title = next.displayTitle,
                    originalTitle = next.name.takeIf { it.isNotBlank() && it != next.nameCn },
                    type = next.type,
                    sources = setOf(BangumiCandidateSource.SEQUEL_GRAPH),
                )
                return cand to mapped
            }
        }
        return null
    }

    private fun pickBestSequel(
        related: List<BangumiRelatedSubject>,
        visited: Set<Long>,
        formHint: MediaFormHint,
    ): BangumiRelatedSubject? {
        val sequels = related
            .filter { it.relation == BangumiCjkLexicon.RELATION_SEQUEL && it.id > 0L && it.id !in visited }
            .sortedWith(
                compareBy<BangumiRelatedSubject> { it.date.isNullOrBlank() }
                    .thenBy { it.date.orEmpty() }
                    .thenBy { it.id },
            )
        if (sequels.isEmpty()) return null
        if (sequels.size == 1) return sequels.single()
        val wantMovie = formHint == MediaFormHint.MOVIE
        return sequels.firstOrNull { item ->
            BangumiCjkLexicon.isMovieTitle(item.displayTitle, item.name) == wantMovie
        } ?: sequels.first()
    }

    private fun canWriteFolderCache(
        folderCacheKey: String?,
        signals: MediaIdentitySignals?,
        mediaForm: MediaFormHint,
        manual: Boolean,
    ): Boolean {
        if (folderCacheKey.isNullOrBlank() || signals == null) return false
        if (signals.isGenericFolder || signals.isHeterogeneousFolder) return false
        if (manual) return !signals.isSpecial
        if (signals.isSpecial) return false
        if (mediaForm == MediaFormHint.MOVIE || signals.mediaFormHint == MediaFormHint.MOVIE) return false
        return signals.regularSiblingCount >= 2 && signals.episodeHint != null
    }

    private fun shouldUseFolderConsensusEntry(
        entry: FolderConsensusCacheEntry,
        signals: MediaIdentitySignals,
    ): Boolean {
        val cachedForm = runCatching { MediaFormHint.valueOf(entry.mediaForm) }.getOrDefault(MediaFormHint.UNKNOWN)
        val curForm = signals.mediaFormHint
        if (cachedForm == MediaFormHint.TV && curForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP)) {
            return false
        }
        if (cachedForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {
            return false
        }
        if (cachedForm == MediaFormHint.MOVIE && signals.episodeHint != null && signals.regularSiblingCount >= 3) {
            return false
        }
        val fileOnlySignals = MediaIdentityParser.parse(signals.fileName)
        val fileTitle = fileOnlySignals.seriesRoot
        if (fileTitle.isNotBlank()) {
            val overlapCached = BangumiCandidateScoring.hasTitleOverlap(fileTitle, entry.animeTitle)
            val overlapRoot = BangumiCandidateScoring.hasTitleOverlap(fileTitle, signals.seriesRoot)
            val overlapSample = entry.sampleFileTitle.isNotBlank() &&
                BangumiCandidateScoring.hasTitleOverlap(fileTitle, entry.sampleFileTitle)
            if (!overlapCached && !overlapRoot && !overlapSample) {
                val fileIsPureLatin = isPureLatinTitle(fileTitle)
                val sameScriptConflict = if (fileIsPureLatin) {
                    (entry.sampleFileTitle.isNotBlank() && isPureLatinTitle(entry.sampleFileTitle)) ||
                        (entry.animeTitle.isNotBlank() && isPureLatinTitle(entry.animeTitle)) ||
                        (signals.seriesRoot.isNotBlank() && isPureLatinTitle(signals.seriesRoot))
                } else {
                    true
                }
                if (sameScriptConflict) return false
            }
        }
        return true
    }

    private fun extractSampleFileTitle(signals: MediaIdentitySignals?): String {
        val fileName = signals?.fileName?.takeIf { it.isNotBlank() } ?: return ""
        return MediaIdentityParser.parse(fileName).seriesRoot
    }

    private fun isPureLatinTitle(raw: String): Boolean {
        val norm = BangumiCandidateScoring.normalizeTitle(raw)
        return norm.isNotEmpty() && norm.all { it in 'a'..'z' || it in '0'..'9' }
    }

    private fun inferMediaForm(subject: BangumiCandidate?, signals: MediaIdentitySignals?): MediaFormHint {
        val platform = subject?.platform?.trim().orEmpty()
        return when {
            platform in BangumiCandidateScoring.MOVIE_PLATFORMS -> MediaFormHint.MOVIE
            platform == "OVA" -> MediaFormHint.OVA
            platform in BangumiCandidateScoring.TV_SERIES_PLATFORMS -> MediaFormHint.TV
            signals != null && signals.mediaFormHint != MediaFormHint.UNKNOWN -> signals.mediaFormHint
            else -> MediaFormHint.UNKNOWN
        }
    }

    companion object {
        private val monotonicOrigin = TimeSource.Monotonic.markNow()
        private val defaultMonotonicClockMs: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }
        private const val BANGUMI_ANIME_TYPE = 2
        private const val BANGUMI_REAL_TYPE = 6
        private const val MAX_HTTP_BUDGET = 8
        private const val MAX_SEARCH_QUERIES = 3
        private const val MAX_SEQUEL_HOPS = 4
        const val DEFAULT_SOFT_TIME_BUDGET_MS = 12_000L
        const val DEFAULT_HARD_TIME_BUDGET_MS = 18_000L
        private const val EARLY_STOP_SCORE = 130
        private const val EARLY_STOP_MARGIN = 40

        internal fun resolveEpisodeFromList(episodes: List<BangumiEpisodeRef>, spec: BangumiEpisodeLocateSpec): Pair<BangumiEpisodeRef?, Boolean> =
            BangumiCandidateScoring.resolveEpisodeFromList(episodes, spec)

        internal fun disambiguateCandidates(
            candidates: List<BangumiCandidate>,
            queryTitle: String,
            targetSeason: Int?,
            episodeNumber: Int?,
            signals: MediaIdentitySignals? = null,
            allowedTypes: List<Int> = listOf(BANGUMI_ANIME_TYPE),
        ): BangumiSelectionResult =
            BangumiCandidateScoring.disambiguateCandidates(candidates, queryTitle, targetSeason, episodeNumber, signals, allowedTypes)

        internal fun extractCandidatePart(c: BangumiCandidate): Int? = BangumiCandidateScoring.extractCandidatePart(c)

        internal fun computeAutoCacheTtlMillis(airDate: String?, conflict: Boolean, nowMs: Long = currentTimeMillis()): Long =
            BangumiCandidateScoring.computeAutoCacheTtlMillis(airDate, conflict, nowMs)

        internal fun isNoiseVideoQuery(raw: String): Boolean = BangumiCandidateScoring.isNoiseVideoQuery(raw)
    }
}
