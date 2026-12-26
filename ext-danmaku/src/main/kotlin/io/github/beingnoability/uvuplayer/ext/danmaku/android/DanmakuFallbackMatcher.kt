package io.github.beingnoability.uvuplayer.ext.danmaku.android

import android.content.Context
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuFolderBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceError
import io.github.beingnoability.uvuplayer.ext.danmaku.ExternalDanmakuAttachment
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.danmaku.canWriteFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.shouldUseFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.ext.runtime.SidecarFile
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import kotlinx.coroutines.withTimeoutOrNull

internal data class SuggestedDanmakuCandidates(
    val sourceId: String,
    val series: List<DanmakuSeriesCandidate> = emptyList(),
    val items: List<DanmakuItemCandidate> = emptyList(),
) {
    val isNotEmpty: Boolean get() = series.isNotEmpty() || items.isNotEmpty()
    val count: Int get() = if (series.isNotEmpty()) series.size else items.size
}

internal data class SingleSourceAttempt(
    val hit: DanmakuMatchHit? = null,
    val items: List<DanmakuItem> = emptyList(),
    val persistedUserOffsetSec: Double? = null,
    val suggested: SuggestedDanmakuCandidates? = null,
    val error: DanmakuSourceError? = null,
)

internal data class HintRescueHit(
    val source: DanmakuSource,
    val hit: DanmakuMatchHit,
    val items: List<DanmakuItem>,
    val persistedUserOffsetSec: Double? = null,
)

internal sealed interface FallbackChainOutcome {
    data class Matched(
        val source: DanmakuSource,
        val hit: DanmakuMatchHit,
        val items: List<DanmakuItem>,
        val persistedUserOffsetSec: Double? = null,
    ) : FallbackChainOutcome

    data class Unmatched(
        val bestSuggested: SuggestedDanmakuCandidates?,
        val lastError: DanmakuSourceError?,
    ) : FallbackChainOutcome

    data object Cancelled : FallbackChainOutcome
}

/**
 * 多源弹幕回落探测、上下文构建与自动/手动绑定持久化策略：
 * 对单源依次执行「单集绑定缓存探查 → 目录绑定传播 → 源自动匹配与置信度分类」，
 * 会话互斥锁/epoch/MANUAL_EMPTY 哨兵由 `DanmakuSessionController` 独占持有。
 */
internal class DanmakuFallbackMatcher(
    private val bindingStore: DanmakuBindingStore,
    private val mediaCacheKey: String,
    private val mediaKey: String,
    private val folderCacheKey: String?,
    private val persistHistory: Boolean,
    private val hasStructuredIdentifiers: Boolean,
    private val singleSourceTimeoutMs: Long,
    private val fetchTimeoutMs: Long,
    private val payloadCache: DanmakuPayloadCache? = null,
) {
    private sealed interface CacheProbeResult {
        data class Terminal(val attempt: SingleSourceAttempt) : CacheProbeResult
        data class Continue(val error: DanmakuSourceError? = null) : CacheProbeResult
    }

    suspend fun runFallbackChain(
        orderedSources: List<DanmakuSource>,
        matchCtx: DanmakuMatchContext,
        forceRefresh: Boolean = false,
        isStillCurrent: () -> Boolean,
    ): FallbackChainOutcome {
        var lastError: DanmakuSourceError? = null
        var bestSuggested: SuggestedDanmakuCandidates? = null
        for (source in orderedSources) {
            if (!isStillCurrent()) return FallbackChainOutcome.Cancelled
            if (!source.isConfigured) continue
            val attempt = tryMatchSingleSource(source, matchCtx, forceRefresh = forceRefresh)
            if (!isStillCurrent()) return FallbackChainOutcome.Cancelled
            if (attempt.hit != null) {
                return FallbackChainOutcome.Matched(
                    source = source,
                    hit = attempt.hit,
                    items = attempt.items,
                    persistedUserOffsetSec = attempt.persistedUserOffsetSec,
                )
            }
            if (bestSuggested == null && attempt.suggested != null) bestSuggested = attempt.suggested
            if (attempt.error != null) lastError = attempt.error
        }
        return FallbackChainOutcome.Unmatched(bestSuggested, lastError)
    }

    suspend fun tryMatchSingleSource(
        source: DanmakuSource,
        matchCtx: DanmakuMatchContext,
        forceRefresh: Boolean = false,
    ): SingleSourceAttempt {
        var singleError: DanmakuSourceError? = null

        when (val epProbe = probeEpisodeBindingCache(source, forceRefresh)) {
            is CacheProbeResult.Terminal -> return epProbe.attempt
            is CacheProbeResult.Continue -> epProbe.error?.let { singleError = it }
        }

        when (val folderProbe = probeFolderBindingCache(source, matchCtx, forceRefresh)) {
            is CacheProbeResult.Terminal -> return folderProbe.attempt
            is CacheProbeResult.Continue -> folderProbe.error?.let { singleError = it }
        }

        return executeAutoMatchAndClassify(source, matchCtx, priorError = singleError, forceRefresh = forceRefresh)
    }

    private fun isCacheableRemote(sourceId: String, originKind: MatchOriginKind): Boolean =
        sourceId != LOCAL_DANMAKU_SOURCE_ID &&
            originKind != MatchOriginKind.LOCAL_SIDECAR &&
            originKind != MatchOriginKind.EXTERNAL_ATTACHED &&
            originKind != MatchOriginKind.LOCAL_IMPORT

    private suspend fun fetchItemsWithCache(
        source: DanmakuSource,
        itemId: String,
        originKind: MatchOriginKind,
        forceRefresh: Boolean,
    ): Result<List<DanmakuItem>>? {
        val cacheable = isCacheableRemote(source.sourceId, originKind)
        if (!forceRefresh && persistHistory && cacheable) {
            val cachedItems = payloadCache?.get(source.sourceId, itemId, persistHistory = persistHistory)
            if (!cachedItems.isNullOrEmpty()) {
                return Result.success(cachedItems)
            }
        }
        val fetchedRes = withTimeoutOrNull(fetchTimeoutMs) {
            runSuspendCatching { source.fetchDanmaku(itemId) }.getOrElse { Result.failure(it) }
        } ?: return null
        val items = fetchedRes.getOrNull()
        if (!items.isNullOrEmpty() && persistHistory && cacheable) {
            payloadCache?.put(source.sourceId, itemId, items, persistHistory = persistHistory)
        }
        return fetchedRes
    }

    private suspend fun loadPersistedUserOffset(sourceId: String, itemId: String): Double? {
        if (!persistHistory || sourceId == LOCAL_DANMAKU_SOURCE_ID || itemId.isBlank()) return null
        val binding = bindingStore.loadEpisode(sourceId, mediaCacheKey) ?: return null
        return if (binding.itemId == itemId) binding.userTimeOffsetSec else null
    }

    private suspend fun probeEpisodeBindingCache(
        source: DanmakuSource,
        forceRefresh: Boolean,
    ): CacheProbeResult {
        val cached = if (persistHistory) bindingStore.loadEpisode(source.sourceId, mediaCacheKey) else null
        if (cached == null || cached.explicitlyEmpty || cached.itemId.isBlank() || (!cached.manual && hasStructuredIdentifiers)) {
            return CacheProbeResult.Continue()
        }
        val originKind = runCatching { MatchOriginKind.valueOf(cached.originKind) }.getOrDefault(MatchOriginKind.FOLDER_CACHE)
        val fetchedRes = fetchItemsWithCache(source, cached.itemId, originKind, forceRefresh)
            ?: return CacheProbeResult.Continue(DanmakuSourceError.Network("Timeout"))

        val items = fetchedRes.getOrNull()
        if (!items.isNullOrEmpty()) {
            val cachedHit = DanmakuMatchHit(
                sourceId = source.sourceId,
                itemId = cached.itemId,
                seriesId = cached.seriesId.takeIf { it.isNotBlank() },
                seriesTitle = cached.seriesTitle,
                itemTitle = cached.itemTitle,
                origin = DanmakuMatchOrigin(originKind),
            )
            return CacheProbeResult.Terminal(
                SingleSourceAttempt(
                    hit = cachedHit,
                    items = items,
                    persistedUserOffsetSec = cached.userTimeOffsetSec,
                ),
            )
        }
        if (fetchedRes.isFailure) {
            val err = source.classifyError(fetchedRes.exceptionOrNull())
            if (err is DanmakuSourceError.RateLimited || err is DanmakuSourceError.AuthFailed) {
                return CacheProbeResult.Terminal(SingleSourceAttempt(error = err))
            }
            return CacheProbeResult.Continue(err)
        }
        return CacheProbeResult.Continue()
    }

    private suspend fun probeFolderBindingCache(
        source: DanmakuSource,
        matchCtx: DanmakuMatchContext,
        forceRefresh: Boolean,
    ): CacheProbeResult {
        if (!persistHistory || !source.capabilities.supportsFolderPropagation || hasStructuredIdentifiers || folderCacheKey.isNullOrBlank()) {
            return CacheProbeResult.Continue()
        }
        val folderBinding = bindingStore.loadFolder(source.sourceId, folderCacheKey) ?: return CacheProbeResult.Continue()
        if (!shouldUseFolderDanmakuBinding(folderBinding, matchCtx.signals)) return CacheProbeResult.Continue()
        val folderOutcome = withTimeoutOrNull(singleSourceTimeoutMs) {
            runSuspendCatching { source.matchFromFolderBinding(folderBinding, matchCtx) }.getOrNull()
        } ?: return CacheProbeResult.Continue(DanmakuSourceError.Network("Timeout"))

        val hit = folderOutcome.hit
        if (hit != null && !hit.ambiguous && hit.confidence != MatchConfidence.LOW) {
            val items = hit.preloadedItems ?: fetchItemsWithCache(source, hit.itemId, hit.origin.kind, forceRefresh)?.getOrNull()
            if (!items.isNullOrEmpty()) {
                persistAutoHit(source, hit, matchCtx)
                val savedOffset = loadPersistedUserOffset(source.sourceId, hit.itemId)
                return CacheProbeResult.Terminal(
                    SingleSourceAttempt(hit = hit, items = items, persistedUserOffsetSec = savedOffset),
                )
            }
        } else if (folderOutcome.error != null) {
            if (folderOutcome.error is DanmakuSourceError.RateLimited || folderOutcome.error is DanmakuSourceError.AuthFailed) {
                return CacheProbeResult.Terminal(SingleSourceAttempt(error = folderOutcome.error))
            }
            return CacheProbeResult.Continue(folderOutcome.error)
        }
        return CacheProbeResult.Continue()
    }

    private suspend fun executeAutoMatchAndClassify(
        source: DanmakuSource,
        matchCtx: DanmakuMatchContext,
        priorError: DanmakuSourceError?,
        forceRefresh: Boolean,
    ): SingleSourceAttempt {
        val autoOutcome = withTimeoutOrNull(singleSourceTimeoutMs) {
            runSuspendCatching { source.autoMatch(matchCtx) }
                .getOrElse { DanmakuMatchOutcome(error = source.classifyError(it)) }
        } ?: return SingleSourceAttempt(error = DanmakuSourceError.Network("Timeout"))
        val effectiveError = autoOutcome.error ?: priorError

        val hit = autoOutcome.hit
        if (autoOutcome.lowConfidenceSkipped || hit == null || hit.ambiguous || hit.confidence == MatchConfidence.LOW) {
            val suggested = classifySuggestedCandidates(source.sourceId, autoOutcome, hit)
            return SingleSourceAttempt(suggested = suggested, error = effectiveError)
        }

        val items = hit.preloadedItems ?: run {
            val fetchRes = fetchItemsWithCache(source, hit.itemId, hit.origin.kind, forceRefresh)
                ?: return SingleSourceAttempt(error = DanmakuSourceError.Network("Timeout"))
            if (fetchRes.isFailure) return SingleSourceAttempt(error = source.classifyError(fetchRes.exceptionOrNull()))
            fetchRes.getOrDefault(emptyList())
        }
        if (isCacheableRemote(source.sourceId, hit.origin.kind)) {
            persistAutoHit(source, hit, matchCtx)
        }
        val savedOffset = loadPersistedUserOffset(source.sourceId, hit.itemId)
        return SingleSourceAttempt(hit = hit, items = items, persistedUserOffsetSec = savedOffset)
    }

    private fun classifySuggestedCandidates(
        sourceId: String,
        outcome: DanmakuMatchOutcome,
        hit: DanmakuMatchHit?,
    ): SuggestedDanmakuCandidates? {
        val explicit = SuggestedDanmakuCandidates(sourceId, outcome.suggestedCandidates, outcome.suggestedItems)
            .takeIf { it.isNotEmpty }
        if (explicit != null) return explicit
        val h = hit ?: return null
        val seriesId = h.seriesId?.takeIf { it.isNotBlank() }
        return when {
            seriesId != null -> SuggestedDanmakuCandidates(
                sourceId = sourceId,
                series = listOf(DanmakuSeriesCandidate(seriesId = seriesId, title = h.seriesTitle.ifBlank { h.itemTitle })),
            )
            h.itemId.isNotBlank() -> SuggestedDanmakuCandidates(
                sourceId = sourceId,
                items = listOf(
                    DanmakuItemCandidate(
                        itemId = h.itemId,
                        seriesId = h.seriesId,
                        seriesTitle = h.seriesTitle,
                        title = h.itemTitle.ifBlank { h.seriesTitle },
                    ),
                ),
            )
            else -> null
        }
    }

    suspend fun persistAutoHit(source: DanmakuSource, hit: DanmakuMatchHit, ctx: DanmakuMatchContext) {
        if (!persistHistory || hit.ambiguous || hit.confidence == MatchConfidence.LOW || hit.itemId.isBlank()) return
        val ttl = DanmakuBindingStore.DEFAULT_AUTO_TTL_MS
        bindingStore.saveEpisode(
            sourceId = source.sourceId,
            mediaCacheKey = mediaCacheKey,
            binding = DanmakuEpisodeBinding(
                sourceId = source.sourceId,
                itemId = hit.itemId,
                seriesId = hit.seriesId.orEmpty(),
                seriesTitle = hit.seriesTitle,
                itemTitle = hit.itemTitle,
                originKind = hit.origin.kind.name,
                updatedAtMs = System.currentTimeMillis(),
                manual = false,
            ),
            ttlMillis = ttl,
            mediaKeyForIndex = mediaKey,
            folderCacheKeyForIndex = folderCacheKey,
        )
        val folderKey = folderCacheKey
        val hitSeriesId = hit.seriesId?.takeIf { it.isNotBlank() }
        if (source.capabilities.supportsFolderPropagation &&
            folderKey != null &&
            hitSeriesId != null &&
            hit.origin.kind in setOf(MatchOriginKind.FINGERPRINT, MatchOriginKind.EXTERNAL_ID) &&
            canWriteFolderDanmakuBinding(folderKey, ctx.signals, ctx.episodeHint, ctx.episodeHint)
        ) {
            bindingStore.saveFolder(
                sourceId = source.sourceId,
                folderCacheKey = folderKey,
                binding = DanmakuFolderBinding(
                    sourceId = source.sourceId,
                    seriesId = hitSeriesId,
                    seriesTitle = hit.seriesTitle,
                    episodeOffset = 0,
                    mediaForm = ctx.signals.mediaFormHint.name,
                    sampleFileTitle = MediaIdentityParser.parse(ctx.signals.fileName).seriesRoot,
                    updatedAtMs = System.currentTimeMillis(),
                    manual = false,
                ),
                ttlMillis = ttl,
            )
        }
    }

    suspend fun persistManualBinding(
        source: DanmakuSource,
        candidate: DanmakuItemCandidate,
        signals: MediaIdentitySignals,
        metadataEpisodeNumber: Int?,
        cleanedFileName: String,
    ) {
        if (!persistHistory) return
        val pickedNum = candidate.episodeNumber?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val localNum = metadataEpisodeNumber?.takeIf { it > 0 }
            ?: signals.episodeHint?.takeIf { it > 0 }
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }
        bindingStore.saveEpisode(
            sourceId = source.sourceId,
            mediaCacheKey = mediaCacheKey,
            binding = DanmakuEpisodeBinding(
                sourceId = source.sourceId,
                itemId = candidate.itemId,
                seriesId = candidate.seriesId.orEmpty(),
                seriesTitle = candidate.seriesTitle,
                itemTitle = candidate.title,
                originKind = MatchOriginKind.MANUAL.name,
                updatedAtMs = System.currentTimeMillis(),
                manual = true,
                explicitlyEmpty = false,
            ),
            mediaKeyForIndex = mediaKey,
            folderCacheKeyForIndex = folderCacheKey,
        )
        val folderKey = folderCacheKey
        val candidateSeriesId = candidate.seriesId?.takeIf { it.isNotBlank() }
        if (source.capabilities.supportsFolderPropagation &&
            folderKey != null &&
            candidateSeriesId != null &&
            pickedNum != null &&
            localNum != null &&
            canWriteFolderDanmakuBinding(folderKey, signals, pickedNum, localNum)
        ) {
            bindingStore.saveFolder(
                sourceId = source.sourceId,
                folderCacheKey = folderKey,
                binding = DanmakuFolderBinding(
                    sourceId = source.sourceId,
                    seriesId = candidateSeriesId,
                    seriesTitle = candidate.seriesTitle,
                    episodeOffset = localNum - pickedNum,
                    mediaForm = signals.mediaFormHint.name,
                    sampleFileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot,
                    updatedAtMs = System.currentTimeMillis(),
                    manual = true,
                ),
            )
        }
    }

    suspend fun probeHintRescue(
        sources: List<DanmakuSource>,
        matchCtx: DanmakuMatchContext,
    ): HintRescueHit? {
        for (source in sources) {
            val outcome = withTimeoutOrNull(singleSourceTimeoutMs) {
                runSuspendCatching { source.matchFromHints(matchCtx) }.getOrNull()
            } ?: continue
            val hit = outcome.hit ?: continue
            if (outcome.lowConfidenceSkipped || hit.ambiguous || hit.confidence == MatchConfidence.LOW) continue
            val items = hit.preloadedItems ?: fetchItemsWithCache(source, hit.itemId, hit.origin.kind, forceRefresh = false)?.getOrNull()
            if (!items.isNullOrEmpty()) {
                if (persistHistory && isCacheableRemote(source.sourceId, hit.origin.kind)) {
                    persistAutoHit(source, hit, matchCtx)
                }
                val savedOffset = loadPersistedUserOffset(source.sourceId, hit.itemId)
                return HintRescueHit(source, hit, items, persistedUserOffsetSec = savedOffset)
            }
        }
        return null
    }
}

internal fun buildDanmakuMatchContext(
    session: ExtensionPlayerSession,
    cleanedFileName: String,
    signals: MediaIdentitySignals,
    extraHints: Map<String, String> = emptyMap(),
): DanmakuMatchContext {
    val bag = session.media.metadataBag
    val seasonHint = bag.seriesTitle?.let(MediaIdentityParser::extractExplicitSeason)
        ?: signals.seasonHint
        ?: MediaIdentityParser.extractExplicitSeason(cleanedFileName)
        ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
    val epHint = if (signals.isSpecial || signals.episodeDecimalHint != null) {
        null
    } else {
        bag.episodeNumber?.takeIf { it > 0 } ?: signals.episodeHint ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
    }
    val mergedHints = LinkedHashMap<String, String>(session.signalBus.hints.value).apply { putAll(extraHints) }
    val bridgedStreamer = MediaWindowStreamer { offset, maxBytes, onChunk ->
        session.media.streamMediaWindow.stream(offset, maxBytes, onChunk)?.let { res ->
            MediaWindowReadResult(bytesRead = res.bytesRead, totalSizeBytes = res.totalSizeBytes)
        }
    }
    return DanmakuMatchContext(
        mediaKey = session.media.mediaKey,
        fileName = cleanedFileName,
        logicalPath = session.media.logicalPath,
        signals = signals,
        fileSizeBytes = session.media.fileSizeBytes,
        seasonHint = seasonHint,
        episodeHint = epHint,
        episodeOrdinalHint = bag.episodeNumber?.takeIf { it > 0 },
        episodeOffsetHint = bag.episodeOffset?.toLong() ?: 0L,
        seriesTitleHint = bag.seriesTitle,
        externalIds = bag.externalIds,
        externalHints = mergedHints,
        streamMediaWindow = bridgedStreamer,
        getOrComputeFingerprint = { cacheKey, compute ->
            val res = session.getOrComputeFingerprint(cacheKey) { hostStreamer ->
                val spiStreamer = MediaWindowStreamer { offset, maxBytes, onChunk ->
                    hostStreamer.stream(offset, maxBytes, onChunk)?.let { r ->
                        MediaWindowReadResult(r.bytesRead, r.totalSizeBytes)
                    }
                }
                compute(spiStreamer)?.let { fp ->
                    io.github.beingnoability.uvuplayer.extension.MediaFingerprintResult(
                        value = fp.value,
                        totalSizeBytes = fp.totalSizeBytes,
                    )
                }
            }
            res?.let { MediaFingerprintResult(it.value, it.totalSizeBytes) }
        },
        loadSiblingSidecar = { suffixes, maxBytes ->
            session.media.loadSiblingSidecar(suffixes, maxBytes)?.let { sc ->
                SidecarFile(sc.fileName, sc.matchedSuffix, sc.bytes)
            }
        },
        externalAttachments = session.media.externalAttachments
            .filter { it.role.equals("danmaku", ignoreCase = true) }
            .map { att ->
                ExternalDanmakuAttachment(
                    displayName = att.displayName,
                    formatHint = att.formatHint,
                    remoteUrl = att.remoteUrl,
                    openBytes = att.openBytes,
                )
            },
    )
}

internal fun resolveOrderedDanmakuSources(
    sourceRegistry: DanmakuSourceRegistry,
    settings: DanmakuExtensionSettings,
    preferredSourceId: String?,
    hasExternalAttachments: Boolean,
): List<DanmakuSource> {
    val base = if (preferredSourceId != null) {
        listOfNotNull(sourceRegistry.find(preferredSourceId)?.source)
    } else {
        sourceRegistry.enabledSourcesOrdered(settings)
    }
    if (preferredSourceId != null || !hasExternalAttachments) return base
    return buildList(base.size + 1) {
        add(sourceRegistry.localSource)
        base.forEach { src -> if (src.sourceId != sourceRegistry.localSource.sourceId) add(src) }
    }
}

internal fun selectSuggestedSeriesTarget(
    items: List<DanmakuItemCandidate>,
    signals: MediaIdentitySignals,
    metadataEpisodeNumber: Int?,
    cleanedFileName: String,
): DanmakuItemCandidate? {
    val localEp = if (signals.isSpecial || signals.episodeDecimalHint != null) {
        null
    } else {
        metadataEpisodeNumber?.takeIf { it > 0 }
            ?: signals.episodeHint?.takeIf { it > 0 }
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }
    }
    val exactMatches = if (localEp != null) {
        items.filter { it.episodeNumber?.trim()?.toIntOrNull() == localEp }
    } else emptyList()
    return when {
        exactMatches.size == 1 -> exactMatches.first()
        items.size == 1 && !signals.isSpecial -> items.first()
        else -> null
    }
}

internal fun formatMatchedDanmakuToast(
    ctx: Context,
    originKind: MatchOriginKind,
    sourceLabel: String,
    seriesTitle: String,
    itemCount: Int,
): String = when (originKind) {
    MatchOriginKind.EXTERNAL_ATTACHED -> ctx.localizedStringOrFallback(
        R.string.dm_toast_external_attached_loaded,
        "Loaded external danmaku ($itemCount)",
        itemCount,
    )
    MatchOriginKind.LOCAL_SIDECAR -> ctx.localizedStringOrFallback(
        R.string.dm_toast_sidecar_loaded,
        "Loaded sidecar danmaku ($itemCount)",
        itemCount,
    )
    MatchOriginKind.HINT_RESCUE -> ctx.localizedStringOrFallback(
        R.string.dm_toast_matched_rescue,
        "Danmaku matched via session hints ($seriesTitle)",
        seriesTitle,
    )
    else -> ctx.localizedStringOrFallback(
        R.string.dm_toast_matched_source,
        "Danmaku matched via $sourceLabel ($seriesTitle)",
        sourceLabel,
        seriesTitle,
    )
}

internal fun formatUnmatchedDanmakuToast(
    ctx: Context,
    error: DanmakuSourceError?,
    hasLowConfidenceCandidates: Boolean,
): String = when (error) {
    is DanmakuSourceError.RateLimited -> error.retryAfterSec?.let {
        ctx.localizedStringOrFallback(R.string.dm_toast_rate_limited_retry, "Danmaku source rate-limited (retry in ~${it}s)", it)
    } ?: ctx.localizedStringOrFallback(R.string.dm_toast_rate_limited, "Danmaku source rate-limited")
    is DanmakuSourceError.AuthFailed -> ctx.localizedStringOrFallback(R.string.dm_toast_auth_failed, "Danmaku source authentication failed.")
    is DanmakuSourceError.Network -> ctx.localizedStringOrFallback(R.string.dm_toast_network_error, "Danmaku network error.")
    null -> if (hasLowConfidenceCandidates) {
        ctx.localizedStringOrFallback(R.string.dm_toast_low_confidence, "Low-confidence danmaku match skipped; pick in Danmaku Settings")
    } else {
        ctx.localizedStringOrFallback(R.string.dm_toast_no_match, "No danmaku matched automatically")
    }
}

internal fun DanmakuSourceError.toUiStatus(): DanmakuUiMatchStatus = when (this) {
    is DanmakuSourceError.RateLimited -> DanmakuUiMatchStatus.RateLimited(retryAfterSec)
    is DanmakuSourceError.AuthFailed -> DanmakuUiMatchStatus.AuthError(detail)
    is DanmakuSourceError.Network -> DanmakuUiMatchStatus.NetworkError(detail)
}
