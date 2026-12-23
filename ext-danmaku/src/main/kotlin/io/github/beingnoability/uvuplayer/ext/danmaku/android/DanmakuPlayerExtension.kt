package io.github.beingnoability.uvuplayer.ext.danmaku.android

import android.content.ComponentCallbacks2
import android.content.Context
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuFolderBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceError
import io.github.beingnoability.uvuplayer.ext.danmaku.ExternalDanmakuAttachment
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.danmaku.android.render.AndroidAtlasDanmakuEngine
import io.github.beingnoability.uvuplayer.ext.danmaku.android.render.DanmakuLayer
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuManualMatchDialog
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuQuickSettingsDialog
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuSettingsSection
import io.github.beingnoability.uvuplayer.ext.danmaku.canWriteFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.shouldUseFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.identity.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.ext.identity.resolveMediaSourceScope
import io.github.beingnoability.uvuplayer.ext.runtime.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.ext.runtime.SidecarFile
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

sealed interface DanmakuUiMatchStatus {
    data object Idle : DanmakuUiMatchStatus
    data object Matching : DanmakuUiMatchStatus
    data class Matched(
        val sourceId: String,
        val sourceDisplayName: String,
        val originKind: MatchOriginKind,
        val seriesTitle: String,
        val itemTitle: String,
        val count: Int,
    ) : DanmakuUiMatchStatus

    data object ClearedByUser : DanmakuUiMatchStatus
    data class LowConfidence(val candidateCount: Int) : DanmakuUiMatchStatus
    data object NoMatch : DanmakuUiMatchStatus
    data class NetworkError(val detail: String) : DanmakuUiMatchStatus
    data class RateLimited(val retryAfterSec: Long?) : DanmakuUiMatchStatus
    data class AuthError(val detail: String) : DanmakuUiMatchStatus
}

/**
 * 通用弹幕扩展宿主（`id = "uvu.ext.danmaku"`，零具体平台编译依赖）：
 * - 通过 `ServiceLoader<DanmakuSourceFactory>` 发现全部弹幕源，按用户配置优先级执行 `FALLBACK_CHAIN`（本地旁挂优先级 0）；
 * - 托管按 `(sourceId, mediaKey)` 隔离的单集/目录绑定仓储与域级 `MANUAL_EMPTY` 哨兵；
 * - 命中后向 `session.signalBus` 发布只读标准线索；未命中时基于总线补充线索做一次轻量反救；
 * - 支持面板一键切源、能力自适应手动匹配弹窗、声明式源设置与自动加密备份。
 */
class DanmakuPlayerExtension : PlayerExtension {
    override val id: String = EXTENSION_ID
    override val displayName: String = "Danmaku"
    override val shortDisplayName: String = "Danmaku"
    override val priority: Int = 10

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.dm_ext_display_name, displayName)

    override fun resolveShortDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.dm_ext_short_name, shortDisplayName)

    internal companion object {
        const val EXTENSION_ID = "uvu.ext.danmaku"
        val extScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initMutex = Mutex()

        @Volatile var hostServices: ExtensionHostServices? = null
        @Volatile var settingsStore: DanmakuExtensionSettingsStore? = null
        @Volatile var cacheKvFile: FileSourceKeyValueStore? = null
        @Volatile var bindingStore: DanmakuBindingStore? = null
        @Volatile var sourceRegistry: DanmakuSourceRegistry? = null
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostServices = services
        initMutex.withLock {
            val store = settingsStore ?: DanmakuExtensionSettingsStore(services.storage, extScope).also {
                settingsStore = it
            }
            store.ensureLoaded()
            if (cacheKvFile == null) {
                val kv = FileSourceKeyValueStore(File(services.appFilesDir, "danmaku_bindings.json"))
                cacheKvFile = kv
                bindingStore = DanmakuBindingStore(kv)
            }
            if (sourceRegistry == null) {
                val reg = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow)
                reg.hydrateAllSourceSettings()
                sourceRegistry = reg
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            AndroidAtlasDanmakuEngine.trimAllActiveMemory()
        }
    }

    override fun onMediaHistoryRemoved(mediaKey: String) {
        extScope.launch { bindingStore?.onMediaHistoryRemoved(mediaKey) }
    }

    override fun onMediaHistoryCleared() {
        extScope.launch { cacheKvFile?.clearAll() }
    }

    override fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "danmaku_match_cache",
            title = context.localizedStringOrFallback(R.string.dm_cache_bucket_title, "Danmaku Match Cache"),
            subtitle = context.localizedStringOrFallback(
                R.string.dm_cache_bucket_subtitle,
                "Auto-match and manual danmaku bindings (re-matches automatically after clearing)",
            ),
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { cacheKvFile?.sizeBytes() ?: 0L },
            clear = { cacheKvFile?.clearAll() },
        ),
    )

    override suspend fun exportBackupData(includeSecrets: Boolean): ExtensionBackupData? {
        val store = settingsStore ?: return null
        val bindings = bindingStore ?: return null
        val registry = sourceRegistry ?: return null
        return registry.exportBackupData(store, bindings, includeSecrets)
    }

    override suspend fun importBackupData(data: ExtensionBackupData, includeSecrets: Boolean) {
        val store = settingsStore ?: return
        val bindings = bindingStore ?: return
        val registry = sourceRegistry ?: return
        registry.importBackupData(store, bindings, data, includeSecrets)
    }

    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
        val store = requireNotNull(settingsStore) { "DanmakuPlayerExtension not initialized" }
        val bindings = requireNotNull(bindingStore)
        val registry = requireNotNull(sourceRegistry)
        val services = requireNotNull(hostServices)
        return DanmakuSessionController(
            session = session,
            settingsStore = store,
            bindingStore = bindings,
            sourceRegistry = registry,
            hasDocumentPicker = services.hasDocumentPicker,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val store = settingsStore ?: return
        val registry = sourceRegistry ?: return
        DanmakuSettingsSection(
            settingsStore = store,
            sourceRegistry = registry,
            isTv = isTv,
            showMessage = showMessage,
        )
    }
}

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
) : ExtensionSessionController {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var activeSourceJob: Job? = null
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

    internal data class SuggestedDanmakuCandidates(
        val sourceId: String,
        val series: List<DanmakuSeriesCandidate> = emptyList(),
        val items: List<DanmakuItemCandidate> = emptyList(),
    ) {
        val isNotEmpty: Boolean get() = series.isNotEmpty() || items.isNotEmpty()
        val count: Int get() = if (series.isNotEmpty()) series.size else items.size
    }

    private data class SingleSourceAttempt(
        val hit: DanmakuMatchHit? = null,
        val items: List<DanmakuItem> = emptyList(),
        val suggested: SuggestedDanmakuCandidates? = null,
        val error: DanmakuSourceError? = null,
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
    var officialShiftSec by mutableStateOf(0.0)
        private set
    private var sessionTimeOffsetSec: Double = 0.0
    private var sessionShowOverride: Boolean? = null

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

    override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    val isManuallyCleared: Boolean get() = matchStatus is DanmakuUiMatchStatus.ClearedByUser

    init {
        syncControlActions()
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            if (loaded.featureEnabled) {
                runFallbackChainLocked(preferredSourceId = null, allowAutoPrompt = true)
            }
            initialDone = true
        }
        scope.launch {
            settingsStore.state.collect { updated ->
                applySettings(updated)
            }
        }
        // 监听跨扩展只读线索总线，若初始未命中且非置空，仅做一次轻量反救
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
        // 监听同目录兄弟文件名异步补建
        scope.launch {
            var lastSiblings = session.media.siblingFileNames
            session.siblingFileNamesFlow.collect { updated ->
                if (updated.isEmpty() || updated == lastSiblings) return@collect
                lastSiblings = updated
                val prev = currentSignals
                val next = MediaIdentityParser.parse(cleanedFileName, session.media.logicalPath, updated)
                currentSignals = next
                val changed = (next.siblingMinEpisode != null && next.siblingMinEpisode!! > 1 && next.siblingMinEpisode != prev.siblingMinEpisode) ||
                    (next.isHeterogeneousFolder != prev.isHeterogeneousFolder) ||
                    (entries.isEmpty() && next.regularSiblingCount != prev.regularSiblingCount)
                if (!changed || siblingRerunDone || !initialDone || !activeSettings.featureEnabled) return@collect
                if (isManuallyCleared || manualEpoch > 0L || entries.isNotEmpty()) return@collect
                pipelineMutex.withLock {
                    if (siblingRerunDone || isManuallyCleared || manualEpoch > 0L || entries.isNotEmpty()) return@withLock
                    siblingRerunDone = true
                    runFallbackChainUnlocked(preferredSourceId = null, allowAutoPrompt = false)
                }
            }
        }
    }

    internal companion object {
        const val DEFAULT_SINGLE_SOURCE_TIMEOUT_MS = 20_000L
        const val DEFAULT_FETCH_TIMEOUT_MS = 12_000L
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
            entries = emptyList()
            suggestedCandidates = null
            matchStatus = DanmakuUiMatchStatus.Idle
        }
        syncControlActions()
    }

    private fun buildMatchContext(extraHints: Map<String, String> = emptyMap()): DanmakuMatchContext {
        val sig = currentSignals
        val bag = session.media.metadataBag
        val seasonHint = bag.seriesTitle?.let(MediaIdentityParser::extractExplicitSeason)
            ?: sig.seasonHint
            ?: MediaIdentityParser.extractExplicitSeason(cleanedFileName)
            ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
        val epHint = if (sig.isSpecial || sig.episodeDecimalHint != null) {
            null
        } else {
            bag.episodeNumber?.takeIf { it > 0 } ?: sig.episodeHint ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
        }
        val mergedHints = LinkedHashMap<String, String>(session.signalBus.hints.value).apply {
            putAll(extraHints)
        }
        val bridgedStreamer = MediaWindowStreamer { offset, maxBytes, onChunk ->
            session.media.streamMediaWindow.stream(offset, maxBytes, onChunk)?.let { res ->
                MediaWindowReadResult(bytesRead = res.bytesRead, totalSizeBytes = res.totalSizeBytes)
            }
        }
        return DanmakuMatchContext(
            mediaKey = session.media.mediaKey,
            fileName = cleanedFileName,
            logicalPath = session.media.logicalPath,
            signals = sig,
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

    /** v1.0 多源有序回落调度（FALLBACK_CHAIN）：先检域级 MANUAL_EMPTY，再按优先级依次探测首个命中即短路。 */
    internal suspend fun runFallbackChainLocked(
        preferredSourceId: String?,
        allowAutoPrompt: Boolean,
    ) = pipelineMutex.withLock {
        runFallbackChainUnlocked(preferredSourceId, allowAutoPrompt)
    }

    private suspend fun runFallbackChainUnlocked(
        preferredSourceId: String?,
        allowAutoPrompt: Boolean,
    ) {
        val runEpoch = ++matchEpoch
        activeSourceJob?.cancel()
        if (!activeSettings.featureEnabled) return

        // 0. 域级 MANUAL_EMPTY 哨兵短路（阻断全部回落源复活；无痕态 persistHistory=false 彻底隔离持久化读盘）
        if (preferredSourceId == null && session.media.persistHistory) {
            val emptyLocked = withContext(ioDispatcher) { bindingStore.isDomainExplicitlyEmpty(mediaCacheKey) }
            if (emptyLocked) {
                if (matchEpoch == runEpoch) {
                    entries = emptyList()
                    suggestedCandidates = null
                    officialShiftSec = 0.0
                    sessionTimeOffsetSec = 0.0
                    activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
                    matchStatus = DanmakuUiMatchStatus.ClearedByUser
                    syncControlActions()
                }
                return
            }
        }

        val baseOrderedSources = if (preferredSourceId != null) {
            listOfNotNull(sourceRegistry.find(preferredSourceId)?.source)
        } else {
            sourceRegistry.enabledSourcesOrdered(activeSettings)
        }
        val matchCtx = buildMatchContext()
        // 当外部调用方显式附带弹幕且非手动指定其他源时，临时将内置 localSource 置顶以优先解析外部附带弹幕，
        // 若全部外部附带弹幕拉取/解析失败则平滑回落至同目录旁挂与后续 FALLBACK_CHAIN 源。
        val orderedSources = if (preferredSourceId == null && matchCtx.externalAttachments.isNotEmpty()) {
            buildList(baseOrderedSources.size + 1) {
                add(sourceRegistry.localSource)
                for (src in baseOrderedSources) {
                    if (src.sourceId != sourceRegistry.localSource.sourceId) add(src)
                }
            }
        } else {
            baseOrderedSources
        }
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
        var lastError: DanmakuSourceError? = null
        var bestSuggested: SuggestedDanmakuCandidates? = null

        val job = scope.launch(ioDispatcher) {
            for (source in orderedSources) {
                if (matchEpoch != runEpoch) return@launch
                if (!source.isConfigured) continue
                // 匹配阶段（20s）与弹幕正文拉取阶段（12s）分别独立限时，避免已匹配成功却在下载弹幕时被误掐断
                val attempt = tryMatchSingleSource(source, matchCtx)
                if (matchEpoch != runEpoch) return@launch
                if (attempt.hit != null) {
                    applyHitOnMain(source, attempt.hit, attempt.items, runEpoch, showToast = activeSettings.showMatchToast)
                    publishHintsAsync(source, attempt.hit)
                    return@launch
                } else {
                    if (bestSuggested == null && attempt.suggested != null) {
                        bestSuggested = attempt.suggested
                    }
                    if (attempt.error != null) {
                        lastError = attempt.error
                    }
                }
            }
            withContext(mainDispatcher) {
                if (matchEpoch != runEpoch || isManuallyCleared) return@withContext
                suggestedCandidates = bestSuggested
                matchStatus = when {
                    lastError != null -> lastError.toUiStatus()
                    bestSuggested != null -> DanmakuUiMatchStatus.LowConfidence(bestSuggested.count)
                    else -> DanmakuUiMatchStatus.NoMatch
                }
                activeSourceId = bestSuggested?.sourceId
                    ?: orderedSources.firstOrNull { it.sourceId != LOCAL_DANMAKU_SOURCE_ID }?.sourceId
                    ?: orderedSources.firstOrNull()?.sourceId
                syncControlActions()
                emitUnmatchedFeedback(lastError, hasLowConfidenceCandidates = bestSuggested != null)
            }
        }
        activeSourceJob = job
        try {
            job.join()
        } finally {
            if (job.isActive) {
                job.cancel()
            }
        }
    }

    private suspend fun tryMatchSingleSource(
        source: DanmakuSource,
        matchCtx: DanmakuMatchContext,
    ): SingleSourceAttempt {
        val bag = session.media.metadataBag
        var singleError: DanmakuSourceError? = null

        // 1. 单源单集绑定缓存（无痕态跳过读盘）
        val cached = if (session.media.persistHistory) bindingStore.loadEpisode(source.sourceId, mediaCacheKey) else null
        if (cached != null && !cached.explicitlyEmpty && cached.itemId.isNotBlank() && (cached.manual || !bag.hasStructuredIdentifiers)) {
            val fetchedRes = withTimeoutOrNull(fetchTimeoutMs) {
                runSuspendCatching { source.fetchDanmaku(cached.itemId) }.getOrElse { Result.failure(it) }
            }
            if (fetchedRes == null) {
                singleError = DanmakuSourceError.Network("Timeout")
            } else {
                val items = fetchedRes.getOrNull()
                if (!items.isNullOrEmpty()) {
                    val originKind = runCatching { MatchOriginKind.valueOf(cached.originKind) }.getOrDefault(MatchOriginKind.FOLDER_CACHE)
                    val cachedHit = DanmakuMatchHit(
                        sourceId = source.sourceId,
                        itemId = cached.itemId,
                        seriesId = cached.seriesId.takeIf { it.isNotBlank() },
                        seriesTitle = cached.seriesTitle,
                        itemTitle = cached.itemTitle,
                        origin = io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin(originKind),
                    )
                    return SingleSourceAttempt(hit = cachedHit, items = items)
                } else if (fetchedRes.isFailure) {
                    val err = source.classifyError(fetchedRes.exceptionOrNull())
                    singleError = err
                    if (err is DanmakuSourceError.RateLimited || err is DanmakuSourceError.AuthFailed) {
                        return SingleSourceAttempt(error = err)
                    }
                }
            }
        }

        // 2. 单源目录绑定传播（无痕态跳过读盘）
        if (session.media.persistHistory && source.capabilities.supportsFolderPropagation && !bag.hasStructuredIdentifiers && !folderCacheKey.isNullOrBlank()) {
            val folderBinding = bindingStore.loadFolder(source.sourceId, folderCacheKey)
            if (folderBinding != null && shouldUseFolderDanmakuBinding(folderBinding, matchCtx.signals)) {
                val folderOutcome = withTimeoutOrNull(singleSourceTimeoutMs) {
                    runSuspendCatching { source.matchFromFolderBinding(folderBinding, matchCtx) }.getOrNull()
                }
                if (folderOutcome == null) {
                    singleError = DanmakuSourceError.Network("Timeout")
                } else {
                    val hit = folderOutcome.hit
                    if (hit != null && !hit.ambiguous && hit.confidence != MatchConfidence.LOW) {
                        val items = hit.preloadedItems ?: withTimeoutOrNull(fetchTimeoutMs) {
                            runSuspendCatching { source.fetchDanmaku(hit.itemId).getOrNull() }.getOrNull()
                        }
                        if (!items.isNullOrEmpty()) {
                            persistAutoHit(source, hit, matchCtx)
                            return SingleSourceAttempt(hit = hit, items = items)
                        }
                    } else if (folderOutcome.error != null) {
                        singleError = folderOutcome.error
                        if (folderOutcome.error is DanmakuSourceError.RateLimited ||
                            folderOutcome.error is DanmakuSourceError.AuthFailed
                        ) {
                            return SingleSourceAttempt(error = folderOutcome.error)
                        }
                    }
                }
            }
        }

        // 3. 源自动匹配（独立 20s 硬超时，绝不阻塞 FALLBACK_CHAIN 后续三方源）
        val autoOutcome = withTimeoutOrNull(singleSourceTimeoutMs) {
            runSuspendCatching { source.autoMatch(matchCtx) }
                .getOrElse { DanmakuMatchOutcome(error = source.classifyError(it)) }
        } ?: return SingleSourceAttempt(error = DanmakuSourceError.Network("Timeout"))
        if (autoOutcome.error != null) {
            singleError = autoOutcome.error
        }
        val explicitSuggested = SuggestedDanmakuCandidates(
            sourceId = source.sourceId,
            series = autoOutcome.suggestedCandidates,
            items = autoOutcome.suggestedItems,
        ).takeIf { it.isNotEmpty }

        val hit = autoOutcome.hit
        if (autoOutcome.lowConfidenceSkipped || hit == null || hit.ambiguous || hit.confidence == MatchConfidence.LOW) {
            // 低置信度/歧义按会话未命中静音：不拉弹幕、不落盘、不广播 SessionSignalBus、不写 MANUAL_EMPTY，继续尝试 FALLBACK_CHAIN 下一源
            val suggested = explicitSuggested ?: hit?.let { h ->
                when {
                    !h.seriesId.isNullOrBlank() -> SuggestedDanmakuCandidates(
                        sourceId = source.sourceId,
                        series = listOf(
                            DanmakuSeriesCandidate(
                                seriesId = h.seriesId!!,
                                title = h.seriesTitle.ifBlank { h.itemTitle },
                            ),
                        ),
                    )
                    h.itemId.isNotBlank() -> SuggestedDanmakuCandidates(
                        sourceId = source.sourceId,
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
            return SingleSourceAttempt(suggested = suggested, error = singleError)
        }

        val items = if (hit.preloadedItems != null) {
            hit.preloadedItems!!
        } else {
            val fetchRes = withTimeoutOrNull(fetchTimeoutMs) {
                runSuspendCatching { source.fetchDanmaku(hit.itemId) }.getOrElse { Result.failure(it) }
            } ?: return SingleSourceAttempt(error = DanmakuSourceError.Network("Timeout"))
            if (fetchRes.isFailure) {
                return SingleSourceAttempt(error = source.classifyError(fetchRes.exceptionOrNull()))
            }
            fetchRes.getOrDefault(emptyList())
        }
        if (hit.origin.kind != MatchOriginKind.LOCAL_SIDECAR &&
            hit.origin.kind != MatchOriginKind.EXTERNAL_ATTACHED &&
            hit.origin.kind != MatchOriginKind.LOCAL_IMPORT
        ) {
            persistAutoHit(source, hit, matchCtx)
        }
        return SingleSourceAttempt(hit = hit, items = items)
    }

    private suspend fun persistAutoHit(source: DanmakuSource, hit: DanmakuMatchHit, ctx: DanmakuMatchContext) {
        if (!session.media.persistHistory || hit.ambiguous || hit.confidence == MatchConfidence.LOW || hit.itemId.isBlank()) return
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
            mediaKeyForIndex = session.media.mediaKey,
            folderCacheKeyForIndex = folderCacheKey,
        )
        if (source.capabilities.supportsFolderPropagation &&
            !hit.seriesId.isNullOrBlank() &&
            hit.origin.kind in setOf(MatchOriginKind.FINGERPRINT, MatchOriginKind.EXTERNAL_ID) &&
            canWriteFolderDanmakuBinding(folderCacheKey, ctx.signals, ctx.episodeHint, ctx.episodeHint)
        ) {
            bindingStore.saveFolder(
                sourceId = source.sourceId,
                folderCacheKey = folderCacheKey!!,
                binding = DanmakuFolderBinding(
                    sourceId = source.sourceId,
                    seriesId = hit.seriesId!!,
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

    private suspend fun runHintRescueLocked(hints: Map<String, String>) {
        val runEpoch = matchEpoch
        val matchCtx = buildMatchContext(extraHints = hints)
        val sources = sourceRegistry.enabledSourcesOrdered(activeSettings)
            .filter { it.sourceId != LOCAL_DANMAKU_SOURCE_ID && it.isConfigured }
        for (source in sources) {
            val outcome = withContext(ioDispatcher) {
                withTimeoutOrNull(singleSourceTimeoutMs) {
                    runSuspendCatching { source.matchFromHints(matchCtx) }.getOrNull()
                }
            } ?: continue
            val hit = outcome.hit ?: continue
            if (outcome.lowConfidenceSkipped || hit.ambiguous || hit.confidence == MatchConfidence.LOW) continue
            val items = hit.preloadedItems ?: withContext(ioDispatcher) {
                withTimeoutOrNull(fetchTimeoutMs) {
                    runSuspendCatching { source.fetchDanmaku(hit.itemId).getOrNull() }.getOrNull()
                }
            }
            if (!items.isNullOrEmpty() && matchEpoch == runEpoch && !isManuallyCleared) {
                applyHitOnMain(source, hit, items, runEpoch, showToast = activeSettings.showMatchToast)
                return
            }
        }
    }

    private suspend fun applyHitOnMain(
        source: DanmakuSource,
        hit: DanmakuMatchHit,
        items: List<DanmakuItem>,
        expectedEpoch: Long,
        showToast: Boolean,
    ) = withContext(mainDispatcher) {
        if (matchEpoch != expectedEpoch) return@withContext
        activeSourceId = source.sourceId
        entries = items
        suggestedCandidates = null
        if (source.capabilities.supportsOfficialShift && hit.shiftSec != 0) {
            officialShiftSec = hit.shiftSec.toDouble().coerceIn(-60.0, 60.0)
            sessionTimeOffsetSec = officialShiftSec
            activeConfig = activeConfig.copy(timeOffsetSec = sessionTimeOffsetSec)
        } else {
            officialShiftSec = 0.0
        }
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
        if (showToast) {
            val msg = when (hit.origin.kind) {
                MatchOriginKind.EXTERNAL_ATTACHED -> session.context.localizedStringOrFallback(
                    R.string.dm_toast_external_attached_loaded,
                    "Loaded external danmaku (${items.size})",
                    items.size,
                )
                MatchOriginKind.LOCAL_SIDECAR -> session.context.localizedStringOrFallback(
                    R.string.dm_toast_sidecar_loaded,
                    "Loaded sidecar danmaku (${items.size})",
                    items.size,
                )
                MatchOriginKind.HINT_RESCUE -> session.context.localizedStringOrFallback(
                    R.string.dm_toast_matched_rescue,
                    "Danmaku matched via session hints (${hit.seriesTitle})",
                    hit.seriesTitle,
                )
                else -> session.context.localizedStringOrFallback(
                    R.string.dm_toast_matched_source,
                    "Danmaku matched via $srcLabel (${hit.seriesTitle})",
                    srcLabel,
                    hit.seriesTitle,
                )
            }
            session.showToast(msg)
        }
    }

    private fun publishHintsAsync(source: DanmakuSource, hit: DanmakuMatchHit) {
        if (hit.publishedHints.isNotEmpty()) {
            session.signalBus.publish(source.sourceId, hit.publishedHints)
        }
        scope.launch(ioDispatcher) {
            val extra = runSuspendCatching { source.resolveAdditionalHints(hit) }.getOrDefault(emptyMap())
            if (extra.isNotEmpty()) {
                session.signalBus.publish(source.sourceId, extra)
            }
        }
    }

    private fun emitUnmatchedFeedback(error: DanmakuSourceError?, hasLowConfidenceCandidates: Boolean) {
        val ctx = session.context
        if (activeSettings.showMatchToast) {
            when (error) {
                is DanmakuSourceError.RateLimited -> {
                    val msg = error.retryAfterSec?.let {
                        ctx.localizedStringOrFallback(R.string.dm_toast_rate_limited_retry, "Danmaku source rate-limited (retry in ~${it}s)", it)
                    } ?: ctx.localizedStringOrFallback(R.string.dm_toast_rate_limited, "Danmaku source rate-limited")
                    session.showToast(msg)
                }
                is DanmakuSourceError.AuthFailed -> session.showToast(
                    ctx.localizedStringOrFallback(R.string.dm_toast_auth_failed, "Danmaku source authentication failed."),
                )
                is DanmakuSourceError.Network -> session.showToast(
                    ctx.localizedStringOrFallback(R.string.dm_toast_network_error, "Danmaku network error."),
                )
                null -> session.showToast(
                    if (hasLowConfidenceCandidates) {
                        ctx.localizedStringOrFallback(
                            R.string.dm_toast_low_confidence,
                            "Low-confidence danmaku match skipped; pick in Danmaku Settings",
                        )
                    } else {
                        ctx.localizedStringOrFallback(R.string.dm_toast_no_match, "No danmaku matched automatically")
                    },
                )
            }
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
            val items = itemsRes.getOrNull().orEmpty()
            val sig = currentSignals
            val localEp = if (sig.isSpecial || sig.episodeDecimalHint != null) {
                null
            } else {
                session.media.metadataBag.episodeNumber?.takeIf { it > 0 }
                    ?: sig.episodeHint?.takeIf { it > 0 }
                    ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }
            }
            val exactMatches = if (localEp != null) {
                items.filter { it.episodeNumber?.trim()?.toIntOrNull() == localEp }
            } else {
                emptyList()
            }
            val autoTarget = when {
                exactMatches.size == 1 -> exactMatches.first()
                items.size == 1 && !sig.isSpecial -> items.first()
                else -> null
            }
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
            runFallbackChainLocked(preferredSourceId = sourceId, allowAutoPrompt = false)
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
        activeSourceId = source.sourceId
        entries = fetched
        suggestedCandidates = null
        pendingManualSeries = null
        officialShiftSec = 0.0
        val srcLabel = sourceName(source)
        matchStatus = DanmakuUiMatchStatus.Matched(
            sourceId = source.sourceId,
            sourceDisplayName = srcLabel,
            originKind = MatchOriginKind.MANUAL,
            seriesTitle = candidate.seriesTitle.ifBlank { candidate.title },
            itemTitle = candidate.title,
            count = fetched.size,
        )
        syncControlActions()
        val sig = currentSignals
        val pickedNum = candidate.episodeNumber?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val localNum = session.media.metadataBag.episodeNumber?.takeIf { it > 0 }
            ?: sig.episodeHint?.takeIf { it > 0 }
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }

        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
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
                    mediaKeyForIndex = session.media.mediaKey,
                    folderCacheKeyForIndex = folderCacheKey,
                )
                if (source.capabilities.supportsFolderPropagation &&
                    !candidate.seriesId.isNullOrBlank() &&
                    canWriteFolderDanmakuBinding(folderCacheKey, sig, pickedNum, localNum)
                ) {
                    bindingStore.saveFolder(
                        sourceId = source.sourceId,
                        folderCacheKey = folderCacheKey!!,
                        binding = DanmakuFolderBinding(
                            sourceId = source.sourceId,
                            seriesId = candidate.seriesId!!,
                            seriesTitle = candidate.seriesTitle,
                            episodeOffset = localNum!! - pickedNum!!,
                            mediaForm = sig.mediaFormHint.name,
                            sampleFileTitle = MediaIdentityParser.parse(sig.fileName).seriesRoot,
                            updatedAtMs = System.currentTimeMillis(),
                            manual = true,
                        ),
                    )
                }
            }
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
                origin = io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin(MatchOriginKind.MANUAL),
                publishedHints = manualHints,
            ),
        )
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.dm_toast_manual_matched,
                "Danmaku matched: ${candidate.seriesTitle.ifBlank { candidate.title }}",
                candidate.seriesTitle.ifBlank { candidate.title },
            ),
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
                matchStatus = DanmakuUiMatchStatus.Matched(
                    sourceId = LOCAL_DANMAKU_SOURCE_ID,
                    sourceDisplayName = sourceName(sourceRegistry.localSource),
                    originKind = MatchOriginKind.LOCAL_IMPORT,
                    seriesTitle = File(path).name,
                    itemTitle = "",
                    count = parsed.size,
                )
                syncControlActions()
                session.showToast(
                    session.context.localizedStringOrFallback(
                        R.string.dm_toast_local_loaded,
                        "Loaded local danmaku (${parsed.size})",
                        parsed.size,
                    ),
                )
            } else {
                session.showToast(
                    session.context.localizedStringOrFallback(R.string.dm_toast_local_empty, "No valid danmaku found in file"),
                )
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
        entries = emptyList()
        suggestedCandidates = null
        pendingManualSeries = null
        officialShiftSec = 0.0
        sessionTimeOffsetSec = 0.0
        activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
        matchStatus = DanmakuUiMatchStatus.ClearedByUser
        syncControlActions()
        session.showToast(
            session.context.localizedStringOrFallback(R.string.dm_toast_cleared, "Set to no danmaku for this episode"),
        )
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
            withContext(ioDispatcher) {
                bindingStore.clearDomainExplicitEmpty(mediaCacheKey)
            }
        }
        session.showToast(
            session.context.localizedStringOrFallback(R.string.dm_toast_reset_auto, "Restoring automatic danmaku match…"),
        )
        runFallbackChainLocked(preferredSourceId = null, allowAutoPrompt = false)
    }

    fun toggleOverlay() {
        if (!activeSettings.featureEnabled) return
        val nextEnabled = !activeConfig.enabled
        sessionShowOverride = nextEnabled
        val next = activeConfig.copy(enabled = nextEnabled)
        activeConfig = next
        syncControlActions()
        session.showToast(
            if (next.enabled) {
                session.context.localizedStringOrFallback(R.string.dm_toast_enabled, "Danmaku enabled")
            } else {
                session.context.localizedStringOrFallback(R.string.dm_toast_disabled, "Danmaku disabled")
            },
        )
    }

    fun updateConfig(next: DanmakuConfig) {
        val clampedOffset = next.timeOffsetSec.coerceIn(
            io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds.TIME_OFFSET_MIN,
            io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds.TIME_OFFSET_MAX,
        )
        sessionTimeOffsetSec = clampedOffset
        if (next.enabled != activeConfig.enabled) {
            sessionShowOverride = next.enabled
        }
        val normalized = next.copy(timeOffsetSec = clampedOffset).clamped()
        activeConfig = normalized
        syncControlActions()
        scope.launch { settingsStore.update { it.withDanmakuStyleConfig(normalized) } }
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
        val highlightQuickSettings = matchStatus is DanmakuUiMatchStatus.LowConfidence
        mutableControlActions.value = listOf(
            ExtensionControlAction(
                actionId = "danmaku_toggle",
                label = if (enabled) {
                    ctx.localizedStringOrFallback(R.string.dm_action_hide, "Hide Danmaku")
                } else {
                    ctx.localizedStringOrFallback(R.string.dm_action_show, "Show Danmaku")
                },
                shortLabel = if (enabled) {
                    ctx.localizedStringOrFallback(R.string.dm_action_short_on, "Danmaku On")
                } else {
                    ctx.localizedStringOrFallback(R.string.dm_action_short_off, "Danmaku Off")
                },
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
                highlighted = highlightQuickSettings,
                priority = 20,
                placement = ExtensionActionPlacement.PRIMARY,
                onClick = { setQuickSettingsVisible(true) },
            ),
        )
    }

    override fun requestCloseModal(): Boolean = when {
        showManualMatch -> {
            setManualMatchVisible(false)
            true
        }
        showQuickSettings -> {
            setQuickSettingsVisible(false)
            true
        }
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
                onSelectSuggestedSeries = ::bindSuggestedSeries,
                onSelectSuggestedItem = ::bindSuggestedItem,
                modifier = panelMod,
                onConfigChange = ::updateConfig,
                onSelectSource = ::switchSource,
                onOpenManualMatch = {
                    setQuickSettingsVisible(false)
                    setManualMatchVisible(true)
                },
                onClearMatch = { scope.launch { applyManualClear() } },
                onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
                onImportLocalFile = {
                    setQuickSettingsVisible(false)
                    val mimes = sourceRegistry.localSource.capabilities.localImportMimeTypes.toTypedArray().ifEmpty { arrayOf("*/*") }
                    session.pickLocalExternalFile(mimes) { path -> importLocalFile(path) }
                },
                onDismiss = { setQuickSettingsVisible(false) },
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
                onConfirm = { src, cand ->
                    setManualMatchVisible(false)
                    scope.launch { applyManualSelection(src, cand) }
                },
                onClearMatch = {
                    setManualMatchVisible(false)
                    scope.launch { applyManualClear() }
                },
                onResetAutoMatch = {
                    setManualMatchVisible(false)
                    scope.launch { resetManualClearAndRematch() }
                },
                onDismiss = { setManualMatchVisible(false) },
            )
        }
    }

    override fun onKeyEvent(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_D -> {
            if (activeSettings.featureEnabled) {
                toggleOverlay()
                true
            } else false
        }
        else -> false
    }

    override fun release() {
        activeSourceJob?.cancel()
        scope.cancel()
    }
}

private fun DanmakuSourceError.toUiStatus(): DanmakuUiMatchStatus = when (this) {
    is DanmakuSourceError.RateLimited -> DanmakuUiMatchStatus.RateLimited(retryAfterSec)
    is DanmakuSourceError.AuthFailed -> DanmakuUiMatchStatus.AuthError(detail)
    is DanmakuSourceError.Network -> DanmakuUiMatchStatus.NetworkError(detail)
}
