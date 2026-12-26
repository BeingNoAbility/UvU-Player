package io.github.beingnoability.uvuplayer.ext.danmaku.android

import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuTimelineDensity
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.danmaku.android.render.DanmakuLayer
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuManualMatchCallbacks
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuManualMatchDialog
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuManualMatchParams
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuQuickSettingsCallbacks
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuQuickSettingsDialog
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuQuickSettingsState
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.identity.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.ext.identity.resolveMediaSourceScope
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal class DanmakuSessionController(
    private val session: ExtensionPlayerSession,
    private val settingsStore: DanmakuExtensionSettingsStore,
    private val bindingStore: DanmakuBindingStore,
    private val sourceRegistry: DanmakuSourceRegistry,
    private val hasDocumentPicker: () -> Boolean = { false },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val singleSourceTimeoutMs: Long = DEFAULT_SINGLE_SOURCE_TIMEOUT_MS,
    private val fetchTimeoutMs: Long = DEFAULT_FETCH_TIMEOUT_MS,
    private val payloadCache: DanmakuPayloadCache? = null,
    private val densityDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val offsetPersistDebounceMs: Long = DEFAULT_OFFSET_PERSIST_DEBOUNCE_MS,
    private val persistScope: CoroutineScope = DanmakuPlayerExtension.extScope,
) : ExtensionSessionController {

    private data class PendingOffsetPersist(val sourceId: String, val mediaCacheKey: String, val offsetSec: Double)

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var activeSourceJob: Job? = null
    private var densityJob: Job? = null
    private var offsetPersistJob: Job? = null
    private val pendingOffsetLock = Any()
    @Volatile private var pendingEpisodeOffsetPersist: PendingOffsetPersist? = null
    private val pipelineMutex = Mutex()

    private val cleanedFileName: String = session.media.fileName
        .takeIf { it.isNotBlank() }
        ?: decodeUrlComponentPreservingPlus(
            session.media.urlOrPath.substringBefore('#').substringBefore('?').substringAfterLast('/'),
        )

    @Volatile
    private var currentSignals: MediaIdentitySignals = MediaIdentityParser.parse(
        fileName = cleanedFileName,
        logicalPath = session.media.logicalPath,
        siblingFileNames = session.media.siblingFileNames,
    )

    private val mediaCacheKey: String = session.media.stableRemoteKey ?: session.media.mediaKey
    private val folderCacheKey: String? = buildScopedFolderCacheKey(
        sourceScope = resolveMediaSourceScope(session.media.sourceProviderId, session.media.mediaKey),
        normalizedParentDir = currentSignals.normalizedParentDir,
    )

    private val fallbackMatcher = DanmakuFallbackMatcher(
        bindingStore = bindingStore,
        mediaCacheKey = mediaCacheKey,
        mediaKey = session.media.mediaKey,
        folderCacheKey = folderCacheKey,
        persistHistory = session.media.persistHistory,
        hasStructuredIdentifiers = session.media.metadataBag.hasStructuredIdentifiers,
        singleSourceTimeoutMs = singleSourceTimeoutMs,
        fetchTimeoutMs = fetchTimeoutMs,
        payloadCache = payloadCache,
    )

    var entries by mutableStateOf<List<DanmakuItem>>(emptyList())
        private set
    var matchStatus by mutableStateOf<DanmakuUiMatchStatus>(DanmakuUiMatchStatus.Idle)
        private set
    var suggestedCandidates by mutableStateOf<SuggestedDanmakuCandidates?>(null)
        private set
    var activeConfig by mutableStateOf(settingsStore.state.value.toDanmakuConfig(isTv = session.isTvDevice))
        private set
    var activeSourceId by mutableStateOf<String?>(null)
        private set
    var officialShiftSec by mutableDoubleStateOf(0.0)
        private set
    private var sessionTimeOffsetSec: Double = 0.0
    private var sessionShowOverride: Boolean? = null
    private var lastObservedDurationMs: Long = session.playbackState.value.durationMs

    private var activeSettings = settingsStore.state.value
    private var showQuickSettings by mutableStateOf(false)
    private var showManualMatch by mutableStateOf(false)
    private var pendingManualSeries by mutableStateOf<DanmakuSeriesCandidate?>(null)
    private var matchEpoch = 0L
    private var manualEpoch = 0L
    private var hintRescueDone = false
    private var siblingRerunDone = false
    private var initialDone = false

    private val mutableHasActiveModal = MutableStateFlow(false)
    override val hasActiveModal: StateFlow<Boolean> = mutableHasActiveModal.asStateFlow()

    private val mutableControlActions = MutableStateFlow<List<ExtensionControlAction>>(emptyList())
    override val controlActions: StateFlow<List<ExtensionControlAction>> = mutableControlActions.asStateFlow()

    private val mutableTimelineDensityBuckets = MutableStateFlow(FloatArray(0))
    override val timelineDensityBuckets: StateFlow<FloatArray> = mutableTimelineDensityBuckets.asStateFlow()

    override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    val isManuallyCleared: Boolean get() = matchStatus is DanmakuUiMatchStatus.ClearedByUser

    init {
        syncControlActions()
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            if (loaded.featureEnabled) runFallbackChainLocked(preferredSourceId = null)
            initialDone = true
        }
        scope.launch { settingsStore.state.collect(::applySettings) }
        scope.launch {
            session.playbackState
                .map { it.durationMs }
                .distinctUntilChanged()
                .collect { durationMs ->
                    lastObservedDurationMs = durationMs
                    scheduleTimelineDensityUpdate()
                }
        }
        scope.launch {
            session.signalBus.hints.collect { hints ->
                if (hints.isEmpty() || hintRescueDone || !initialDone || !activeSettings.featureEnabled) return@collect
                if (isManuallyCleared || entries.isNotEmpty() || manualEpoch > 0L) return@collect
                pipelineMutex.withLock {
                    if (hintRescueDone || isManuallyCleared || entries.isNotEmpty() || manualEpoch > 0L) return@withLock
                    hintRescueDone = true
                    runHintRescueLocked(hints)
                }
            }
        }
        scope.launch {
            var lastSiblings = session.media.siblingFileNames
            session.siblingFileNamesFlow.collect { updated ->
                if (updated.isEmpty() || updated == lastSiblings) return@collect
                lastSiblings = updated
                val prev = currentSignals
                val next = MediaIdentityParser.parse(cleanedFileName, session.media.logicalPath, updated)
                currentSignals = next
                val nextMinEp = next.siblingMinEpisode
                val changed = (nextMinEp != null && nextMinEp > 1 && nextMinEp != prev.siblingMinEpisode) ||
                    (next.isHeterogeneousFolder != prev.isHeterogeneousFolder) ||
                    (entries.isEmpty() && next.regularSiblingCount != prev.regularSiblingCount)
                if (!changed || siblingRerunDone || !initialDone || !activeSettings.featureEnabled) return@collect
                if (isManuallyCleared || manualEpoch > 0L || entries.isNotEmpty()) return@collect
                pipelineMutex.withLock {
                    if (siblingRerunDone || isManuallyCleared || manualEpoch > 0L || entries.isNotEmpty()) return@withLock
                    siblingRerunDone = true
                    runFallbackChainUnlocked(preferredSourceId = null)
                }
            }
        }
    }

    internal companion object {
        const val DEFAULT_SINGLE_SOURCE_TIMEOUT_MS = 20_000L
        const val DEFAULT_FETCH_TIMEOUT_MS = 12_000L
        const val DEFAULT_OFFSET_PERSIST_DEBOUNCE_MS = 500L
    }

    private fun isChineseLocale(): Boolean {
        val lang = runCatching {
            session.context.resources.configuration.locales[0]?.language
        }.getOrNull() ?: Locale.getDefault().language
        return lang.equals("zh", ignoreCase = true)
    }

    private fun sourceName(source: DanmakuSource): String = source.displayName.resolve(isChineseLocale())

    private fun applySettings(settings: DanmakuExtensionSettings) {
        activeSettings = settings
        activeConfig = settings.toDanmakuConfig(isTv = session.isTvDevice).copy(
            enabled = sessionShowOverride ?: settings.defaultShow,
            timeOffsetSec = sessionTimeOffsetSec,
        )
        if (!settings.featureEnabled) {
            activeSourceJob?.cancel()
            cancelPendingEpisodeOffsetPersist()
            entries = emptyList()
            suggestedCandidates = null
            matchStatus = DanmakuUiMatchStatus.Idle
        }
        syncControlActions()
        scheduleTimelineDensityUpdate()
    }

    /** 多源有序回落调度（FALLBACK_CHAIN）：先检域级 MANUAL_EMPTY，再按优先级依次探测首个命中即短路。 */
    internal suspend fun runFallbackChainLocked(
        preferredSourceId: String?,
        forceRefresh: Boolean = false,
    ) = pipelineMutex.withLock {
        runFallbackChainUnlocked(preferredSourceId, forceRefresh = forceRefresh)
    }

    private suspend fun runFallbackChainUnlocked(
        preferredSourceId: String?,
        forceRefresh: Boolean = false,
    ) {
        val runEpoch = ++matchEpoch
        activeSourceJob?.cancel()
        if (!activeSettings.featureEnabled) return
        if (preferredSourceId == null && session.media.persistHistory) {
            val emptyLocked = withContext(ioDispatcher) { bindingStore.isDomainExplicitlyEmpty(mediaCacheKey) }
            if (emptyLocked) {
                if (matchEpoch == runEpoch) resetClearedStateOnMain()
                return
            }
        }
        val matchCtx = buildDanmakuMatchContext(session, cleanedFileName, currentSignals)
        val orderedSources = resolveOrderedDanmakuSources(
            sourceRegistry,
            activeSettings,
            preferredSourceId,
            matchCtx.externalAttachments.isNotEmpty(),
        )
        if (orderedSources.isEmpty()) {
            if (matchEpoch == runEpoch) {
                suggestedCandidates = null
                matchStatus = DanmakuUiMatchStatus.Idle
                syncControlActions()
            }
            return
        }

        suggestedCandidates = null
        matchStatus = DanmakuUiMatchStatus.Matching
        syncControlActions()
        val job = scope.launch(ioDispatcher) {
            val outcome = fallbackMatcher.runFallbackChain(
                orderedSources = orderedSources,
                matchCtx = matchCtx,
                forceRefresh = forceRefresh,
            ) { matchEpoch == runEpoch }
            when (outcome) {
                is FallbackChainOutcome.Matched -> {
                    applyHitOnMain(
                        source = outcome.source,
                        hit = outcome.hit,
                        items = outcome.items,
                        expectedEpoch = runEpoch,
                        showToast = activeSettings.showMatchToast,
                        persistedUserOffsetSec = outcome.persistedUserOffsetSec,
                    )
                    publishHintsAsync(outcome.source, outcome.hit)
                }
                is FallbackChainOutcome.Unmatched -> applyUnmatchedOnMain(orderedSources, outcome, runEpoch)
                FallbackChainOutcome.Cancelled -> Unit
            }
        }
        activeSourceJob = job
        try {
            job.join()
        } finally {
            if (job.isActive) job.cancel()
        }
    }

    private suspend fun applyUnmatchedOnMain(
        orderedSources: List<DanmakuSource>,
        outcome: FallbackChainOutcome.Unmatched,
        runEpoch: Long,
    ) = withContext(mainDispatcher) {
        if (matchEpoch != runEpoch || isManuallyCleared) return@withContext
        val bestSuggested = outcome.bestSuggested
        suggestedCandidates = bestSuggested
        matchStatus = when {
            outcome.lastError != null -> outcome.lastError.toUiStatus()
            bestSuggested != null -> DanmakuUiMatchStatus.LowConfidence(bestSuggested.count)
            else -> DanmakuUiMatchStatus.NoMatch
        }
        activeSourceId = bestSuggested?.sourceId
            ?: orderedSources.firstOrNull { it.sourceId != LOCAL_DANMAKU_SOURCE_ID }?.sourceId
            ?: orderedSources.firstOrNull()?.sourceId
        syncControlActions()
        if (activeSettings.showMatchToast) {
            session.showToast(formatUnmatchedDanmakuToast(session.context, outcome.lastError, bestSuggested != null))
        }
    }

    private fun resetClearedStateOnMain() {
        cancelPendingEpisodeOffsetPersist()
        entries = emptyList()
        suggestedCandidates = null
        pendingManualSeries = null
        officialShiftSec = 0.0
        sessionTimeOffsetSec = 0.0
        activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
        matchStatus = DanmakuUiMatchStatus.ClearedByUser
        syncControlActions()
        scheduleTimelineDensityUpdate()
    }

    private suspend fun runHintRescueLocked(hints: Map<String, String>) {
        val runEpoch = matchEpoch
        val matchCtx = buildDanmakuMatchContext(session, cleanedFileName, currentSignals, extraHints = hints)
        val sources = sourceRegistry.enabledSourcesOrdered(activeSettings)
            .filter { it.sourceId != LOCAL_DANMAKU_SOURCE_ID && it.isConfigured }
        val rescue = withContext(ioDispatcher) { fallbackMatcher.probeHintRescue(sources, matchCtx) } ?: return
        if (matchEpoch == runEpoch && !isManuallyCleared) {
            applyHitOnMain(
                source = rescue.source,
                hit = rescue.hit,
                items = rescue.items,
                expectedEpoch = runEpoch,
                showToast = activeSettings.showMatchToast,
                persistedUserOffsetSec = rescue.persistedUserOffsetSec,
            )
        }
    }

    private suspend fun applyHitOnMain(
        source: DanmakuSource,
        hit: DanmakuMatchHit,
        items: List<DanmakuItem>,
        expectedEpoch: Long,
        showToast: Boolean,
        persistedUserOffsetSec: Double? = null,
    ) = withContext(mainDispatcher) {
        if (matchEpoch != expectedEpoch) return@withContext
        cancelPendingEpisodeOffsetPersist()
        activeSourceId = source.sourceId
        entries = items
        suggestedCandidates = null
        val officialShift = if (source.capabilities.supportsOfficialShift && hit.shiftSec != 0) {
            hit.shiftSec.toDouble().coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX)
        } else {
            null
        }
        officialShiftSec = officialShift ?: 0.0
        val userOffset = DanmakuBindingStore.normalizeEpisodeOffset(persistedUserOffsetSec)
        sessionTimeOffsetSec = userOffset ?: officialShift ?: 0.0
        activeConfig = activeConfig.copy(timeOffsetSec = sessionTimeOffsetSec)
        val srcLabel = sourceName(source)
        matchStatus = DanmakuUiMatchStatus.Matched(
            sourceId = source.sourceId,
            sourceDisplayName = srcLabel,
            originKind = hit.origin.kind,
            seriesTitle = hit.seriesTitle.ifBlank { cleanedFileName },
            itemTitle = hit.itemTitle,
            count = items.size,
        )
        syncControlActions()
        scheduleTimelineDensityUpdate()
        if (showToast) {
            session.showToast(formatMatchedDanmakuToast(session.context, hit.origin.kind, srcLabel, hit.seriesTitle, items.size))
        }
    }

    private fun publishHintsAsync(source: DanmakuSource, hit: DanmakuMatchHit) {
        if (hit.publishedHints.isNotEmpty()) session.signalBus.publish(source.sourceId, hit.publishedHints)
        scope.launch(ioDispatcher) {
            val extra = runSuspendCatching { source.resolveAdditionalHints(hit) }.getOrDefault(emptyMap())
            if (extra.isNotEmpty()) session.signalBus.publish(source.sourceId, extra)
        }
    }

    /** 点选内联疑似番剧候选：按当前集号直接拉取并绑定，无法唯一映射集号时平滑展开手动弹窗第 2 步选集。 */
    fun bindSuggestedSeries(series: DanmakuSeriesCandidate) {
        val sourceId = suggestedCandidates?.sourceId ?: activeSourceId ?: return
        val source = sourceRegistry.find(sourceId)?.source ?: return
        val reqEpoch = matchEpoch
        setQuickSettingsVisible(false)
        scope.launch {
            val itemsRes = withContext(ioDispatcher) {
                runSuspendCatching { source.listSeriesItems(series.seriesId) }.getOrElse { Result.failure(it) }
            }
            if (matchEpoch != reqEpoch) return@launch
            val autoTarget = selectSuggestedSeriesTarget(
                itemsRes.getOrNull().orEmpty(),
                currentSignals,
                session.media.metadataBag.episodeNumber,
                cleanedFileName,
            )
            if (autoTarget != null) {
                applyManualSelection(source, autoTarget)
            } else {
                activeSourceId = source.sourceId
                pendingManualSeries = series
                setManualMatchVisible(true)
            }
        }
    }

    /** 点选内联疑似单集条目候选：直接绑定。 */
    fun bindSuggestedItem(candidate: DanmakuItemCandidate) {
        val sourceId = suggestedCandidates?.sourceId ?: activeSourceId ?: return
        val source = sourceRegistry.find(sourceId)?.source ?: return
        setQuickSettingsVisible(false)
        scope.launch { applyManualSelection(source, candidate) }
    }

    /** 一键切源：取消上一任务并按所选源执行匹配/加载（清除域级置空锁）。 */
    fun switchSource(sourceId: String) {
        scope.launch {
            if (session.media.persistHistory) {
                withContext(ioDispatcher) { bindingStore.clearDomainExplicitEmpty(mediaCacheKey) }
            }
            runFallbackChainLocked(preferredSourceId = sourceId)
        }
    }

    /** 手动匹配确认：严格先拉取弹幕，拉取失败仅报错绝不落盘 0 弹幕绑定！ */
    suspend fun applyManualSelection(source: DanmakuSource, candidate: DanmakuItemCandidate) {
        val reqEpoch = ++matchEpoch
        manualEpoch++
        activeSourceJob?.cancel()
        val fetchRes = withContext(ioDispatcher) {
            runSuspendCatching { source.fetchDanmaku(candidate.itemId) }.getOrElse { Result.failure(it) }
        }
        if (matchEpoch != reqEpoch) return
        if (fetchRes.isFailure) {
            session.showToast(
                session.context.localizedStringOrFallback(
                    R.string.dm_toast_manual_fetch_failed,
                    "Failed to fetch danmaku; previous binding unchanged",
                ),
            )
            return
        }
        val fetched = fetchRes.getOrDefault(emptyList())
        cancelPendingEpisodeOffsetPersist()
        if (fetched.isNotEmpty() && source.sourceId != LOCAL_DANMAKU_SOURCE_ID) {
            withContext(ioDispatcher) {
                payloadCache?.put(source.sourceId, candidate.itemId, fetched, persistHistory = session.media.persistHistory)
            }
        }
        val savedOffset = if (session.media.persistHistory && source.sourceId != LOCAL_DANMAKU_SOURCE_ID) {
            withContext(ioDispatcher) {
                bindingStore.loadEpisode(source.sourceId, mediaCacheKey)
                    ?.takeIf { it.itemId == candidate.itemId }
                    ?.userTimeOffsetSec
            }
        } else {
            null
        }
        activeSourceId = source.sourceId
        entries = fetched
        suggestedCandidates = null
        pendingManualSeries = null
        officialShiftSec = 0.0
        sessionTimeOffsetSec = DanmakuBindingStore.normalizeEpisodeOffset(savedOffset) ?: 0.0
        activeConfig = activeConfig.copy(timeOffsetSec = sessionTimeOffsetSec)
        matchStatus = DanmakuUiMatchStatus.Matched(
            sourceId = source.sourceId,
            sourceDisplayName = sourceName(source),
            originKind = MatchOriginKind.MANUAL,
            seriesTitle = candidate.seriesTitle.ifBlank { candidate.title },
            itemTitle = candidate.title,
            count = fetched.size,
        )
        syncControlActions()
        scheduleTimelineDensityUpdate()
        withContext(ioDispatcher) {
            fallbackMatcher.persistManualBinding(
                source,
                candidate,
                currentSignals,
                session.media.metadataBag.episodeNumber,
                cleanedFileName,
            )
        }
        val manualHints = buildMap {
            val title = candidate.seriesTitle.ifBlank { candidate.title }.trim()
            if (title.isNotEmpty()) put(StandardHintKeys.SERIES_TITLE, title)
        }
        publishHintsAsync(
            source,
            DanmakuMatchHit(
                sourceId = source.sourceId,
                itemId = candidate.itemId,
                seriesId = candidate.seriesId,
                seriesTitle = candidate.seriesTitle,
                itemTitle = candidate.title,
                origin = DanmakuMatchOrigin(MatchOriginKind.MANUAL),
                publishedHints = manualHints,
            ),
        )
        val displayTitle = candidate.seriesTitle.ifBlank { candidate.title }
        session.showToast(
            session.context.localizedStringOrFallback(R.string.dm_toast_manual_matched, "Danmaku matched: $displayTitle", displayTitle),
        )
    }

    fun importLocalFile(path: String) {
        val reqEpoch = ++matchEpoch
        manualEpoch++
        scope.launch {
            val parsed = withContext(ioDispatcher) {
                runSuspendCatching { sourceRegistry.localSource.parseLocalImportFile(path) }.getOrDefault(emptyList())
            }
            if (matchEpoch != reqEpoch) return@launch
            if (parsed.isNotEmpty()) {
                if (session.media.persistHistory) {
                    withContext(ioDispatcher) { bindingStore.clearDomainExplicitEmpty(mediaCacheKey) }
                }
                activeSourceId = LOCAL_DANMAKU_SOURCE_ID
                entries = parsed
                suggestedCandidates = null
                officialShiftSec = 0.0
                sessionTimeOffsetSec = 0.0
                activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
                matchStatus = DanmakuUiMatchStatus.Matched(
                    sourceId = LOCAL_DANMAKU_SOURCE_ID,
                    sourceDisplayName = sourceName(sourceRegistry.localSource),
                    originKind = MatchOriginKind.LOCAL_IMPORT,
                    seriesTitle = File(path).name,
                    itemTitle = "",
                    count = parsed.size,
                )
                syncControlActions()
                scheduleTimelineDensityUpdate()
                session.showToast(
                    session.context.localizedStringOrFallback(R.string.dm_toast_local_loaded, "Loaded local danmaku (${parsed.size})", parsed.size),
                )
            } else {
                session.showToast(session.context.localizedStringOrFallback(R.string.dm_toast_local_empty, "No valid danmaku found in file"))
            }
        }
    }

    /** 域级显式置空（写入 `(*, mediaCacheKey)` 哨兵阻断全部回落源复活）。 */
    suspend fun applyManualClear() {
        val reqEpoch = ++matchEpoch
        manualEpoch++
        activeSourceJob?.cancel()
        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
                bindingStore.saveDomainExplicitEmpty(mediaCacheKey, mediaKeyForIndex = session.media.mediaKey)
                folderCacheKey?.let { bindingStore.clearAllAutoFoldersForKey(it) }
            }
        }
        if (matchEpoch != reqEpoch) return
        resetClearedStateOnMain()
        session.showToast(session.context.localizedStringOrFallback(R.string.dm_toast_cleared, "Set to no danmaku for this episode"))
    }

    /** 解除域级置空、清除源瞬时熔断状态并立即重新执行多源自动回落匹配。 */
    suspend fun resetManualClearAndRematch() {
        manualEpoch = 0L
        hintRescueDone = false
        withContext(ioDispatcher) {
            sourceRegistry.enabledSourcesOrdered(activeSettings).forEach { source ->
                runSuspendCatching { source.resetTransientHealth() }
            }
        }
        if (session.media.persistHistory) {
            withContext(ioDispatcher) { bindingStore.clearDomainExplicitEmpty(mediaCacheKey) }
        }
        session.showToast(session.context.localizedStringOrFallback(R.string.dm_toast_reset_auto, "Restoring automatic danmaku match…"))
        runFallbackChainLocked(preferredSourceId = null, forceRefresh = true)
    }

    fun toggleOverlay() {
        if (!activeSettings.featureEnabled) return
        val nextEnabled = !activeConfig.enabled
        sessionShowOverride = nextEnabled
        val next = activeConfig.copy(enabled = nextEnabled)
        activeConfig = next
        syncControlActions()
        scheduleTimelineDensityUpdate()
        session.showToast(
            if (next.enabled) session.context.localizedStringOrFallback(R.string.dm_toast_enabled, "Danmaku enabled")
            else session.context.localizedStringOrFallback(R.string.dm_toast_disabled, "Danmaku disabled"),
        )
    }

    fun updateConfig(next: DanmakuConfig) {
        val clampedOffset = next.timeOffsetSec.coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX)
        val offsetChanged = abs(clampedOffset - sessionTimeOffsetSec) >= 1e-6
        val enabledChanged = next.enabled != activeConfig.enabled
        sessionTimeOffsetSec = clampedOffset
        if (enabledChanged) sessionShowOverride = next.enabled
        val normalized = next.copy(timeOffsetSec = clampedOffset).clamped()
        activeConfig = normalized
        syncControlActions()
        if (offsetChanged || enabledChanged) scheduleTimelineDensityUpdate()
        if (offsetChanged) scheduleEpisodeOffsetPersist(clampedOffset)
        scope.launch { settingsStore.update { it.withDanmakuStyleConfig(normalized) } }
    }

    private fun cancelPendingEpisodeOffsetPersist() {
        offsetPersistJob?.cancel()
        synchronized(pendingOffsetLock) { pendingEpisodeOffsetPersist = null }
    }

    private fun scheduleEpisodeOffsetPersist(offsetSec: Double) {
        cancelPendingEpisodeOffsetPersist()
        val targetSourceId = activeSourceId?.takeIf { session.media.persistHistory && it != LOCAL_DANMAKU_SOURCE_ID } ?: return
        val pending = PendingOffsetPersist(targetSourceId, mediaCacheKey, offsetSec)
        synchronized(pendingOffsetLock) { pendingEpisodeOffsetPersist = pending }
        offsetPersistJob = scope.launch {
            if (offsetPersistDebounceMs > 0L) delay(offsetPersistDebounceMs)
            withContext(ioDispatcher) {
                bindingStore.updateEpisodeOffset(pending.sourceId, pending.mediaCacheKey, pending.offsetSec)
            }
            synchronized(pendingOffsetLock) {
                if (pendingEpisodeOffsetPersist === pending) pendingEpisodeOffsetPersist = null
            }
        }
    }

    private fun scheduleTimelineDensityUpdate() {
        densityJob?.cancel()
        val enabled = activeSettings.featureEnabled && activeConfig.enabled && activeSettings.showTimelineDensity
        val items = entries
        val durationSec = lastObservedDurationMs / 1000.0
        val offsetSec = activeConfig.timeOffsetSec
        if (!enabled || items.size < DanmakuTimelineDensity.MIN_ITEMS_FOR_DENSITY ||
            !durationSec.isFinite() || durationSec < DanmakuTimelineDensity.MIN_DURATION_SEC
        ) {
            if (mutableTimelineDensityBuckets.value.isNotEmpty()) mutableTimelineDensityBuckets.value = FloatArray(0)
            return
        }
        densityJob = scope.launch(densityDispatcher) {
            val buckets = DanmakuTimelineDensity.computeNormalizedBuckets(items, durationSec, offsetSec)
            withContext(mainDispatcher) {
                if (buckets.isNotEmpty() || mutableTimelineDensityBuckets.value.isNotEmpty()) {
                    mutableTimelineDensityBuckets.value = buckets
                }
            }
        }
    }

    private fun manualCapableSources(): List<DanmakuSource> =
        sourceRegistry.enabledSourcesOrdered(activeSettings).filter {
            it.isConfigured && it.capabilities.manualMatchMode in setOf(
                DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE,
                DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH,
                DanmakuManualMatchMode.DIRECT_ID_OR_URL,
            )
        }

    private fun setQuickSettingsVisible(visible: Boolean) {
        showQuickSettings = visible
        mutableHasActiveModal.value = showQuickSettings || showManualMatch
    }

    private fun setManualMatchVisible(visible: Boolean) {
        showManualMatch = visible
        if (!visible) pendingManualSeries = null
        mutableHasActiveModal.value = showQuickSettings || showManualMatch
    }

    private fun syncControlActions() {
        val ctx = session.context
        if (!activeSettings.featureEnabled) {
            mutableControlActions.value = emptyList()
            return
        }
        val enabled = activeConfig.enabled
        mutableControlActions.value = listOf(
            ExtensionControlAction(
                actionId = "danmaku_toggle",
                label = if (enabled) ctx.localizedStringOrFallback(R.string.dm_action_hide, "Hide Danmaku")
                else ctx.localizedStringOrFallback(R.string.dm_action_show, "Show Danmaku"),
                shortLabel = if (enabled) ctx.localizedStringOrFallback(R.string.dm_action_short_on, "Danmaku On")
                else ctx.localizedStringOrFallback(R.string.dm_action_short_off, "Danmaku Off"),
                icon = ExtensionActionIcon.Danmaku,
                active = enabled,
                priority = 30,
                placement = ExtensionActionPlacement.PRIMARY,
                onClick = ::toggleOverlay,
            ),
            ExtensionControlAction(
                actionId = "danmaku_quick_settings",
                label = ctx.localizedStringOrFallback(R.string.dm_action_settings, "Danmaku Settings"),
                shortLabel = ctx.localizedStringOrFallback(R.string.dm_action_settings, "Danmaku Settings"),
                icon = ExtensionActionIcon.Tune,
                active = true,
                highlighted = matchStatus is DanmakuUiMatchStatus.LowConfidence,
                priority = 20,
                placement = ExtensionActionPlacement.PRIMARY,
                onClick = { setQuickSettingsVisible(true) },
            ),
        )
    }

    override fun requestCloseModal(): Boolean = when {
        showManualMatch -> { setManualMatchVisible(false); true }
        showQuickSettings -> { setQuickSettingsVisible(false); true }
        else -> false
    }

    @Composable
    override fun VideoOverlayContent(modifier: Modifier) {
        if (!activeSettings.featureEnabled) return
        val overlayBrightness by session.overlayBrightness.collectAsStateWithLifecycle()
        DanmakuLayer(
            positionFlow = session.positionMs,
            playbackStateFlow = session.playbackState,
            seekEvents = session.seekEvents,
            entries = entries,
            config = activeConfig,
            modifier = modifier,
            isTv = session.isTvDevice,
            overlayBrightness = overlayBrightness,
        )
    }

    @Composable
    override fun PortraitCompanionContent(modifier: Modifier) = Unit

    @Composable
    override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) = Unit

    @Composable
    override fun OverlayDialogsContent() {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useRightDrawer = session.isTvDevice || isLandscape
        val enabledSources = sourceRegistry.enabledSourcesOrdered(activeSettings)
        val remoteSwitchableSources = enabledSources.filter { it.sourceId != LOCAL_DANMAKU_SOURCE_ID && it.isConfigured }
        val manualSources = manualCapableSources()
        val activeSource = activeSourceId?.let { sourceRegistry.find(it)?.source }

        val renderQuick: @Composable (Modifier) -> Unit = { panelMod ->
            val currentSuggested = suggestedCandidates
            DanmakuQuickSettingsDialog(
                state = DanmakuQuickSettingsState(
                    config = activeConfig,
                    matchStatus = matchStatus,
                    officialShiftSec = if (activeSource?.capabilities?.supportsOfficialShift == true) officialShiftSec.roundToInt() else 0,
                    activeSourceId = activeSourceId,
                    switchableSources = remoteSwitchableSources,
                    canManualMatch = manualSources.isNotEmpty() && activeSettings.featureEnabled,
                    canImportLocal = (!session.isTvDevice || hasDocumentPicker()) && activeSettings.featureEnabled,
                    loadedCount = entries.size,
                    isTv = session.isTvDevice,
                    isChinese = isChineseLocale(),
                    suggestedSeries = currentSuggested?.series.orEmpty(),
                    suggestedItems = currentSuggested?.items.orEmpty(),
                ),
                callbacks = DanmakuQuickSettingsCallbacks(
                    onConfigChange = ::updateConfig,
                    onSelectSource = ::switchSource,
                    onOpenManualMatch = { setQuickSettingsVisible(false); setManualMatchVisible(true) },
                    onClearMatch = { scope.launch { applyManualClear() } },
                    onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
                    onImportLocalFile = {
                        setQuickSettingsVisible(false)
                        val mimes = sourceRegistry.localSource.capabilities.localImportMimeTypes.toTypedArray().ifEmpty { arrayOf("*/*") }
                        session.pickLocalExternalFile(mimes) { path -> importLocalFile(path) }
                    },
                    onDismiss = { setQuickSettingsVisible(false) },
                    onSelectSuggestedSeries = ::bindSuggestedSeries,
                    onSelectSuggestedItem = ::bindSuggestedItem,
                ),
                modifier = panelMod,
            )
        }

        if (useRightDrawer) {
            AnimatedVisibility(
                visible = showQuickSettings,
                enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
                modifier = Modifier.fillMaxSize(),
            ) {
                renderQuick(
                    Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                )
            }
        } else if (showQuickSettings) {
            renderQuick(Modifier)
        }

        if (showManualMatch && manualSources.isNotEmpty()) {
            val initialKeyword = currentSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: MediaIdentityParser.cleanSearchKeyword(cleanedFileName)
            val currentSuggested = suggestedCandidates
            val preferredInitSource = currentSuggested?.sourceId?.takeIf { id -> manualSources.any { it.sourceId == id } }
                ?: activeSourceId?.takeIf { id -> manualSources.any { it.sourceId == id } }
                ?: manualSources.first().sourceId
            DanmakuManualMatchDialog(
                params = DanmakuManualMatchParams(
                    sources = manualSources,
                    initialSourceId = preferredInitSource,
                    initialKeyword = initialKeyword,
                    isManuallyCleared = isManuallyCleared,
                    queryCandidates = currentSignals.queryCandidates,
                    episodeHint = session.media.metadataBag.episodeNumber ?: currentSignals.episodeHint,
                    isTv = session.isTvDevice,
                    isChinese = isChineseLocale(),
                    initialSuggestedSourceId = currentSuggested?.sourceId,
                    initialSuggestedSeries = currentSuggested?.series.orEmpty(),
                    initialSuggestedItems = currentSuggested?.items.orEmpty(),
                    initialPreselectedSeries = pendingManualSeries,
                ),
                callbacks = DanmakuManualMatchCallbacks(
                    onConfirm = { src, cand -> setManualMatchVisible(false); scope.launch { applyManualSelection(src, cand) } },
                    onClearMatch = { setManualMatchVisible(false); scope.launch { applyManualClear() } },
                    onResetAutoMatch = { setManualMatchVisible(false); scope.launch { resetManualClearAndRematch() } },
                    onDismiss = { setManualMatchVisible(false) },
                ),
            )
        }
    }

    override fun onKeyEvent(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_D -> {
            if (activeSettings.featureEnabled) { toggleOverlay(); true } else false
        }
        else -> false
    }

    override fun release() {
        val pendingOffset = synchronized(pendingOffsetLock) {
            pendingEpisodeOffsetPersist.also { pendingEpisodeOffsetPersist = null }
        }
        if (pendingOffset != null && session.media.persistHistory) {
            persistScope.launch(ioDispatcher) {
                runSuspendCatching {
                    bindingStore.updateEpisodeOffset(pendingOffset.sourceId, pendingOffset.mediaCacheKey, pendingOffset.offsetSec)
                }
            }
        }
        activeSourceJob?.cancel()
        densityJob?.cancel()
        offsetPersistJob?.cancel()
        scope.cancel()
    }
}
