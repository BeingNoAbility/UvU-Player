package io.github.beingnoability.uvuplayer.ext.comment.android

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentSettingsSection
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentSubjectPickerDialog
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentUiState
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.EpisodeCommentPanel
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.LocalCommentEpisode
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.identity.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.ext.identity.resolveMediaSourceScope
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * 通用评论扩展宿主（`id = "uvu.ext.comment"`，零具体平台编译依赖）：
 * - 通过 `ServiceLoader<CommentSourceFactory>` 发现全部评论源，严格按 `SINGLE_ACTIVE` 单活运行（零后台预拉其他源）；
 * - 持有托管式 `SafeCommentImagePipeline`（强制 HTTPS + 防私网/回环 SSRF + 16 KiB 流式读取）；
 * - 托管按 `(sourceId, mediaCacheKey)` 隔离的绑定仓储与域级 `MANUAL_EMPTY` 哨兵（Tier-1 零 HTTP 短路）；
 * - 支持冷启 `<= 400ms` 复用 `SessionSignalBus` 线索、未命中单次反救、`CompletableDeferred` 共享在途归属等待。
 */
class CommentPlayerExtension : PlayerExtension {
    override val id: String = EXTENSION_ID
    override val displayName: String = "Comments"
    override val shortDisplayName: String = "Comments"
    override val priority: Int = 20

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.cm_ext_display_name, displayName)

    override fun resolveShortDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.cm_ext_short_name, shortDisplayName)

    internal companion object {
        const val EXTENSION_ID = "uvu.ext.comment"
        val extScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initMutex = Mutex()

        @Volatile var hostServices: ExtensionHostServices? = null
        @Volatile var settingsStore: CommentExtensionSettingsStore? = null
        @Volatile var cacheKvFile: FileCommentKeyValueStore? = null
        @Volatile var bindingStore: CommentBindingStore? = null
        @Volatile var sourceRegistry: CommentSourceRegistry? = null
        @Volatile var imagePipeline: SafeCommentImagePipeline? = null
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostServices = services
        initMutex.withLock {
            val store = settingsStore ?: CommentExtensionSettingsStore(services.storage, extScope).also {
                settingsStore = it
            }
            store.ensureLoaded()
            if (cacheKvFile == null) {
                val kv = FileCommentKeyValueStore(File(services.appFilesDir, "comment_bindings.json"))
                cacheKvFile = kv
                bindingStore = CommentBindingStore(kv)
            }
            if (imagePipeline == null) {
                imagePipeline = SafeCommentImagePipeline(
                    httpClientProvider = services.httpClientProvider,
                    sharedProxyProvider = { services.sharedProxyUrlFlow.value.takeIf { it.isNotBlank() } },
                )
            }
            if (sourceRegistry == null) {
                val reg = CommentSourceRegistry(services, services.sharedProxyUrlFlow)
                reg.hydrateAllSourceSettings()
                sourceRegistry = reg
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            extScope.launch { imagePipeline?.clearAllMemoryCaches() }
        }
    }

    override fun onMediaHistoryRemoved(mediaKey: String) {
        extScope.launch { bindingStore?.onMediaHistoryRemoved(mediaKey) }
    }

    override fun onMediaHistoryCleared() {
        extScope.launch {
            cacheKvFile?.clearAll()
            sourceRegistry?.clearAllSourceMemoryCaches()
        }
    }

    override fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "comment_cache",
            title = context.localizedStringOrFallback(R.string.cm_cache_bucket_title, "Comment Match & Image Cache"),
            subtitle = context.localizedStringOrFallback(
                R.string.cm_cache_bucket_subtitle,
                "Comment subject bindings and in-memory image cache",
            ),
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { cacheKvFile?.sizeBytes() ?: 0L },
            clear = {
                cacheKvFile?.clearAll()
                sourceRegistry?.clearAllSourceMemoryCaches()
                imagePipeline?.clearAllMemoryCaches()
            },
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
        val store = requireNotNull(settingsStore) { "CommentPlayerExtension not initialized" }
        val bindings = requireNotNull(bindingStore)
        val registry = requireNotNull(sourceRegistry)
        val pipeline = requireNotNull(imagePipeline)
        val services = requireNotNull(hostServices)
        return CommentSessionController(
            session = session,
            settingsStore = store,
            bindingStore = bindings,
            sourceRegistry = registry,
            imagePipeline = pipeline,
            publishImage = services.publishImage,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val store = settingsStore ?: return
        val registry = sourceRegistry ?: return
        CommentSettingsSection(
            settingsStore = store,
            sourceRegistry = registry,
            isTv = isTv,
            showMessage = showMessage,
        )
    }
}

internal class CommentSessionController(
    private val session: ExtensionPlayerSession,
    private val settingsStore: CommentExtensionSettingsStore,
    private val bindingStore: CommentBindingStore,
    private val sourceRegistry: CommentSourceRegistry,
    private val imagePipeline: SafeCommentImagePipeline,
    private val publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String = { _, _, _ ->
        throw UnsupportedOperationException("publishImage unavailable")
    },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coldStartSignalWaitMs: Long = 400L,
    private val attributionTimeoutMs: Long = DEFAULT_ATTRIBUTION_TIMEOUT_MS,
) : ExtensionSessionController {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var activeSourceScope = CoroutineScope(SupervisorJob() + mainDispatcher)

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

    private var activeSettings = settingsStore.state.value
    var activeSource by mutableStateOf<CommentSource?>(sourceRegistry.resolveDefaultSource(activeSettings))
        private set
    internal var commentUiState by mutableStateOf<CommentUiState?>(
        activeSource?.let { CommentUiState(it, activeSourceScope, ioDispatcher) },
    )
        private set

    var attributionResult by mutableStateOf<CommentAttributionResult?>(null)
        private set
    var commentConfigured by mutableStateOf(false)
        private set
    var attributionTimedOut by mutableStateOf(false)
        private set

    private var showSubjectPicker by mutableStateOf(false)
    private val mutableHasActiveModal = MutableStateFlow(false)
    override val hasActiveModal: StateFlow<Boolean> = mutableHasActiveModal.asStateFlow()

    private val mutableHasPortraitCompanion = MutableStateFlow(false)
    override val hasPortraitCompanion: StateFlow<Boolean> = mutableHasPortraitCompanion.asStateFlow()

    private val mutablePortraitCompanionCollapsed =
        MutableStateFlow(!activeSettings.portraitCommentsDefaultExpanded)
    override val isPortraitCompanionCollapsed: StateFlow<Boolean> = mutablePortraitCompanionCollapsed.asStateFlow()

    private val mutableHasSideDrawer = MutableStateFlow(false)
    override val hasSideDrawer: StateFlow<Boolean> = mutableHasSideDrawer.asStateFlow()

    private val mutableControlActions = MutableStateFlow<List<ExtensionControlAction>>(emptyList())
    override val controlActions: StateFlow<List<ExtensionControlAction>> = mutableControlActions.asStateFlow()

    private var userToggledPortraitCollapse = false
    private var portraitSurfaceMounted = false
    private var sideDrawerMounted = false
    private var initialPipelineReady = false
    private var hintRescueDone = false
    private var attributionEpoch = 0L
    private var manualEpoch = 0L

    private var lastSubjectId: String? = null
    private var lastEpisodeNumber: Long? = null
    private var lastRemoteEpisodeId: String? = null

    private data class InFlightAttribution(
        val sourceId: String,
        val epoch: Long,
        val deferred: CompletableDeferred<CommentAttributionResult?>,
    )

    private val inFlightMutex = Mutex()
    private var inFlightAttribution: InFlightAttribution? = null

    val isManuallyCleared: Boolean get() = attributionResult?.isExplicitlyEmpty == true

    private val isCommentUiVisible: Boolean
        get() = (portraitSurfaceMounted && !mutablePortraitCompanionCollapsed.value) || sideDrawerMounted

    private val isPortraitDefaultExpandedPhone: Boolean
        get() = !session.isTvDevice &&
            !mutablePortraitCompanionCollapsed.value &&
            runCatching { session.context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE }.getOrDefault(false)

    init {
        syncCapabilityFlags(activeSettings)
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            initialPipelineReady = true
            if (loaded.featureEnabled && activeSource != null && (isCommentUiVisible || isPortraitDefaultExpandedPhone)) {
                ensureAttribution(waitForColdStartSignals = true)
            }
        }
        scope.launch {
            settingsStore.state.collect { updated ->
                applySettings(updated)
            }
        }
        // 监听跨扩展只读线索总线：未命中且非置空时最多做 1 次轻量反救
        scope.launch {
            session.signalBus.hints.collect { hints ->
                if (hints.isEmpty() || hintRescueDone || !initialPipelineReady || !activeSettings.featureEnabled) return@collect
                if (isManuallyCleared || manualEpoch > 0L || attributionResult?.subjectId != null) return@collect
                if (!isCommentUiVisible) return@collect
                hintRescueDone = true
                ensureAttribution(waitForColdStartSignals = false)
            }
        }
        scope.launch {
            var lastSiblings = session.media.siblingFileNames
            session.siblingFileNamesFlow.collect { updated ->
                if (updated.isEmpty() || updated == lastSiblings) return@collect
                lastSiblings = updated
                currentSignals = MediaIdentityParser.parse(cleanedFileName, session.media.logicalPath, updated)
            }
        }
    }

    private fun isChineseLocale(): Boolean {
        val lang = runCatching {
            session.context.resources.configuration.locales[0]?.language
        }.getOrNull() ?: Locale.getDefault().language
        return lang.equals("zh", ignoreCase = true)
    }

    private fun sourceName(source: CommentSource): String = source.displayName.resolve(isChineseLocale())

    private fun syncCapabilityFlags(settings: CommentExtensionSettings) {
        val hasSource = activeSource != null
        val enabled = settings.featureEnabled && hasSource
        mutableHasPortraitCompanion.value = !session.isTvDevice && enabled
        mutableHasSideDrawer.value = enabled
        val ctx = session.context
        mutableControlActions.value = if (enabled) {
            listOf(
                ExtensionControlAction(
                    actionId = "ext_comment_drawer",
                    label = ctx.localizedStringOrFallback(R.string.cm_action_comments, "Comments"),
                    shortLabel = ctx.localizedStringOrFallback(R.string.cm_action_comments_short, "Comments"),
                    icon = ExtensionActionIcon.Comment,
                    opensSideDrawer = true,
                    priority = 20,
                    placement = ExtensionActionPlacement.PRIMARY,
                    onClick = {},
                ),
            )
        } else {
            emptyList()
        }
    }

    private fun resetActiveSourceRuntime(nextSource: CommentSource?) {
        commentUiState?.deactivate()
        activeSourceScope.cancel()
        activeSourceScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        activeSource = nextSource
        commentUiState = nextSource?.let { CommentUiState(it, activeSourceScope, ioDispatcher) }
    }

    private fun applySettings(settings: CommentExtensionSettings) {
        activeSettings = settings
        if (!userToggledPortraitCollapse) {
            mutablePortraitCompanionCollapsed.value = !settings.portraitCommentsDefaultExpanded
        }
        val enabledSources = sourceRegistry.enabledSourcesOrdered(settings)
        val currentId = activeSource?.sourceId
        val nextSource = when {
            enabledSources.isEmpty() -> null
            currentId != null && enabledSources.any { it.sourceId == currentId } -> activeSource
            else -> sourceRegistry.resolveDefaultSource(settings)
        }
        if (nextSource?.sourceId != activeSource?.sourceId) {
            attributionEpoch++
            resetActiveSourceRuntime(nextSource)
            attributionResult = null
            commentConfigured = false
            attributionTimedOut = false
            hintRescueDone = false
        }
        syncCapabilityFlags(settings)
        if (!settings.featureEnabled || activeSource == null) {
            commentUiState?.deactivate()
        } else {
            syncVisibility()
        }
    }

    override fun restorePortraitCompanionCollapsed(collapsed: Boolean) {
        userToggledPortraitCollapse = true
        mutablePortraitCompanionCollapsed.value = collapsed
        syncVisibility()
    }

    private fun syncVisibility() {
        if (!activeSettings.featureEnabled || activeSource == null) return
        if (isCommentUiVisible && attributionResult == null && initialPipelineReady) {
            scope.launch { ensureAttribution(waitForColdStartSignals = false) }
            return
        }
        if (!commentConfigured) return
        configureCommentPanel(lastSubjectId, lastEpisodeNumber, lastRemoteEpisodeId)
    }

    /** 单活按需切源：取消上一源任务，绝不后台预拉未选中源，仅对新选源触发归属与加载。 */
    suspend fun switchSource(targetSourceId: String) {
        val nextSource = sourceRegistry.find(targetSourceId)?.source ?: return
        if (nextSource.sourceId == activeSource?.sourceId) return
        attributionEpoch++
        manualEpoch = 0L
        hintRescueDone = false
        inFlightMutex.withLock {
            inFlightAttribution?.deferred?.complete(null)
            inFlightAttribution = null
        }
        resetActiveSourceRuntime(nextSource)
        attributionResult = null
        commentConfigured = false
        attributionTimedOut = false
        lastSubjectId = null
        lastEpisodeNumber = null
        lastRemoteEpisodeId = null
        syncCapabilityFlags(activeSettings)
        ensureAttribution(waitForColdStartSignals = false)
    }

    /** 共享在途归属解析（按 `(sourceId, attributionEpoch)` 严格校验去重，避免切源/重置复用陈旧在途任务导致永久转圈）。 */
    suspend fun ensureAttribution(waitForColdStartSignals: Boolean = false): CommentAttributionResult? {
        val source = activeSource ?: return null
        val startEpoch = attributionEpoch
        val (entry, isOwner) = inFlightMutex.withLock {
            val existing = inFlightAttribution
            if (existing != null &&
                !existing.deferred.isCompleted &&
                existing.sourceId == source.sourceId &&
                existing.epoch == startEpoch
            ) {
                existing to false
            } else {
                val created = InFlightAttribution(
                    sourceId = source.sourceId,
                    epoch = startEpoch,
                    deferred = CompletableDeferred(),
                )
                inFlightAttribution = created
                created to true
            }
        }
        if (!isOwner) return entry.deferred.await()

        try {
            val result = performAttribution(source, startEpoch, waitForColdStartSignals)
            entry.deferred.complete(result)
            return result
        } catch (t: Throwable) {
            entry.deferred.complete(null)
            if (t is kotlinx.coroutines.CancellationException) throw t
            return null
        } finally {
            inFlightMutex.withLock {
                if (inFlightAttribution === entry) inFlightAttribution = null
            }
        }
    }

    private suspend fun performAttribution(
        source: CommentSource,
        startEpoch: Long,
        waitForColdStartSignals: Boolean,
    ): CommentAttributionResult? {
        // Tier 1: 域级 MANUAL_EMPTY 哨兵零 HTTP 短路（无痕态 persistHistory=false 读写双隔离）
        val domainEmpty = if (session.media.persistHistory) {
            withContext(ioDispatcher) { bindingStore.isDomainExplicitlyEmpty(mediaCacheKey) }
        } else {
            false
        }
        if (domainEmpty) {
            val emptyRes = CommentAttributionResult(
                sourceId = source.sourceId,
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = null,
                origin = CommentAttributionOrigin.MANUAL_EMPTY,
            )
            applyAttributionResult(emptyRes, startEpoch, fallbackEpisode = null)
            return emptyRes
        }

        val signals = currentSignals
        val bag = session.media.metadataBag
        val epHint = resolveEpisodeHint(signals)
        val seasonHint = resolveSeasonHint(signals)

        // Tier 2: 单源本地持久化绑定缓存（手动绑定优先；自动缓存受 TTL 保护；无痕态跳过读盘）
        val cached = if (session.media.persistHistory) {
            withContext(ioDispatcher) { bindingStore.load(source.sourceId, mediaCacheKey) }
        } else {
            null
        }
        if (cached != null && !cached.explicitlyEmpty && cached.subjectId.isNotBlank() && (cached.manual || !bag.hasStructuredIdentifiers)) {
            val cachedRes = CommentAttributionResult(
                sourceId = source.sourceId,
                subjectId = cached.subjectId,
                episodeId = cached.episodeId,
                episodeSort = cached.episodeSort,
                episodeTitle = cached.episodeTitle,
                subjectTitle = cached.subjectTitle.takeIf { it.isNotBlank() },
                origin = if (cached.manual) CommentAttributionOrigin.MANUAL_OVERRIDE else CommentAttributionOrigin.LOCAL_CACHE,
            )
            applyAttributionResult(cachedRes, startEpoch, fallbackEpisode = epHint?.toLong())
            return cachedRes
        }

        // 冷启短等 <= 400ms 复用 SessionSignalBus 跨扩展线索（如弹幕源已命中标题/外部 ID）
        if (waitForColdStartSignals && coldStartSignalWaitMs > 0L && session.signalBus.hints.value.isEmpty()) {
            withTimeoutOrNull(coldStartSignalWaitMs) {
                session.signalBus.hints.first { it.isNotEmpty() }
            }
        }

        val mergedHints = buildMap {
            putAll(session.signalBus.hints.value)
            if (StandardHintKeys.SERIES_TITLE !in this) {
                bag.seriesTitle?.takeIf { it.isNotBlank() }?.let { put(StandardHintKeys.SERIES_TITLE, it) }
            }
        }

        val ctx = CommentAttributionContext(
            mediaCacheKey = mediaCacheKey,
            fileName = cleanedFileName,
            signals = signals,
            episodeHint = epHint,
            seasonHint = seasonHint,
            episodeOffsetHint = bag.episodeOffset?.toLong() ?: 0L,
            externalIds = bag.externalIds,
            externalHints = mergedHints,
            folderCacheKey = folderCacheKey,
        )

        val resolvedAttempt = withContext(ioDispatcher) {
            withTimeoutOrNull(attributionTimeoutMs) {
                runSuspendCatching { source.resolveAttribution(ctx) }
            }
        }
        if (attributionEpoch != startEpoch) return attributionResult

        // 宿主级硬超时或网络/源异常：必须落显式终态（origin=NONE, confidence=LOW），绝不留 null 防止 syncVisibility 重复卡死
        if (resolvedAttempt == null || resolvedAttempt.isFailure) {
            val terminal = CommentAttributionResult(
                sourceId = source.sourceId,
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = null,
                origin = CommentAttributionOrigin.NONE,
                confidence = io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence.LOW,
            )
            attributionTimedOut = true
            applyAttributionResult(terminal, startEpoch, fallbackEpisode = null)
            return terminal
        }

        val resolved = resolvedAttempt.getOrNull()
        attributionTimedOut = false

        // 低置信度/冲突严格按未命中静音处理：不拉评论、不落盘、不广播 SessionSignalBus、不写 MANUAL_EMPTY，保留候选供面板内联一键确认
        if (resolved != null && resolved.isLowConfidence) {
            val muted = resolved.copy(
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = null,
                confidence = io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence.LOW,
                publishedHints = emptyMap(),
            )
            applyAttributionResult(muted, startEpoch, fallbackEpisode = null)
            return muted
        }

        if (session.media.persistHistory && resolved != null && !resolved.subjectId.isNullOrBlank()) {
            withContext(ioDispatcher) {
                bindingStore.save(
                    sourceId = source.sourceId,
                    mediaCacheKey = mediaCacheKey,
                    binding = CommentEpisodeBinding(
                        sourceId = source.sourceId,
                        subjectId = resolved.subjectId!!,
                        subjectTitle = resolved.subjectTitle.orEmpty(),
                        episodeId = resolved.episodeId,
                        episodeSort = resolved.episodeSort,
                        episodeTitle = resolved.episodeTitle,
                        manual = false,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                    mediaKeyForIndex = session.media.mediaKey,
                )
            }
        }
        if (resolved != null && resolved.publishedHints.isNotEmpty()) {
            session.signalBus.publish(source.sourceId, resolved.publishedHints)
        }
        applyAttributionResult(resolved, startEpoch, fallbackEpisode = epHint?.toLong())
        return resolved
    }

    private fun applyAttributionResult(
        result: CommentAttributionResult?,
        expectedEpoch: Long,
        fallbackEpisode: Long?,
    ) {
        if (attributionEpoch != expectedEpoch) return
        attributionResult = result
        if (activeSettings.featureEnabled) {
            val ep = result?.episodeSort?.toLong() ?: fallbackEpisode
            configureCommentPanel(result?.subjectId, ep, result?.episodeId)
        }
    }

    /** 手动绑定评论条目（严格 runSuspendCatching，异常提示绝不崩溃，同时自动解除域级置空锁）。 */
    suspend fun applyManualSubjectSelection(candidate: CommentSubjectCandidate) {
        val source = activeSource ?: return
        val manualEpochNow = ++attributionEpoch
        manualEpoch++
        val signals = currentSignals
        val epHint = resolveEpisodeHint(signals)
        val res = withContext(ioDispatcher) {
            runSuspendCatching {
                source.resolveAttribution(
                    CommentAttributionContext(
                        mediaCacheKey = mediaCacheKey,
                        fileName = cleanedFileName,
                        signals = signals,
                        episodeHint = epHint,
                        seasonHint = resolveSeasonHint(signals),
                        manualSubjectId = candidate.subjectId,
                        folderCacheKey = folderCacheKey,
                    ),
                )
            }
        }
        if (attributionEpoch != manualEpochNow) return
        val updated = res.getOrElse {
            session.showToast(
                session.context.localizedStringOrFallback(R.string.cm_toast_bind_failed, "Failed to bind comment subject"),
            )
            return
        }
        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
                bindingStore.save(
                    sourceId = source.sourceId,
                    mediaCacheKey = mediaCacheKey,
                    binding = CommentEpisodeBinding(
                        sourceId = source.sourceId,
                        subjectId = updated.subjectId ?: candidate.subjectId,
                        subjectTitle = updated.subjectTitle ?: candidate.title,
                        episodeId = updated.episodeId,
                        episodeSort = updated.episodeSort,
                        episodeTitle = updated.episodeTitle,
                        manual = true,
                        explicitlyEmpty = false,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                    mediaKeyForIndex = session.media.mediaKey,
                )
            }
        }
        if (updated.publishedHints.isNotEmpty()) {
            session.signalBus.publish(source.sourceId, updated.publishedHints)
        }
        attributionTimedOut = false
        attributionResult = updated
        val ep = updated.episodeSort?.toLong() ?: epHint?.toLong()
        configureCommentPanel(updated.subjectId ?: candidate.subjectId, ep, updated.episodeId)
        val srcLabel = sourceName(source)
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.cm_toast_bound,
                "Bound $srcLabel comments: ${candidate.title}",
                srcLabel,
                candidate.title,
            ),
        )
    }

    /** 显式将本集设为无评论（写入域级 MANUAL_EMPTY 哨兵，跨源不复活）。 */
    suspend fun applyManualClear() {
        val source = activeSource ?: return
        val clearEpoch = ++attributionEpoch
        manualEpoch++
        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
                bindingStore.saveDomainExplicitEmpty(mediaCacheKey, mediaKeyForIndex = session.media.mediaKey)
            }
        }
        if (attributionEpoch != clearEpoch) return
        attributionTimedOut = false
        attributionResult = CommentAttributionResult(
            sourceId = source.sourceId,
            subjectId = null,
            episodeId = null,
            episodeSort = null,
            episodeTitle = null,
            subjectTitle = null,
            origin = CommentAttributionOrigin.MANUAL_EMPTY,
        )
        configureCommentPanel(subjectId = null, episodeNumber = null, remoteEpisodeId = null)
        session.showToast(
            session.context.localizedStringOrFallback(R.string.cm_toast_cleared, "Set to no comments for this episode"),
        )
    }

    /** 解除域级置空锁并重新自动匹配当前评论源。 */
    suspend fun resetManualClearAndRematch() {
        val source = activeSource ?: return
        val resetEpoch = ++attributionEpoch
        manualEpoch = 0L
        hintRescueDone = false
        inFlightMutex.withLock {
            inFlightAttribution?.deferred?.complete(null)
            inFlightAttribution = null
        }
        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
                bindingStore.clearDomainExplicitEmpty(mediaCacheKey)
                bindingStore.clear(source.sourceId, mediaCacheKey)
            }
        }
        withContext(ioDispatcher) { runSuspendCatching { source.resetTransientHealth() } }
        if (attributionEpoch != resetEpoch) return
        attributionTimedOut = false
        attributionResult = null
        commentConfigured = false
        commentUiState?.deactivate()
        session.showToast(
            session.context.localizedStringOrFallback(R.string.cm_toast_reset_auto, "Restoring automatic comment match…"),
        )
        ensureAttribution(waitForColdStartSignals = false)
    }

    /** 识别超时或网络恢复后手动重新触发当前评论源自动归属（不清除域级置空锁，并重置源瞬时熔断状态）。 */
    suspend fun retryAttribution() {
        val source = activeSource ?: return
        if (isManuallyCleared) return
        val retryEpoch = ++attributionEpoch
        inFlightMutex.withLock {
            inFlightAttribution?.deferred?.complete(null)
            inFlightAttribution = null
        }
        withContext(ioDispatcher) { runSuspendCatching { source.resetTransientHealth() } }
        if (attributionEpoch != retryEpoch) return
        attributionTimedOut = false
        attributionResult = null
        commentConfigured = false
        commentUiState?.deactivate()
        ensureAttribution(waitForColdStartSignals = false)
    }

    private fun persistManualEpisodeSelection(ref: CommentEpisodeRef) {
        val source = activeSource ?: return
        attributionEpoch++
        manualEpoch++
        val sortNum = ref.sort.toLong().coerceAtLeast(1L)
        lastRemoteEpisodeId = ref.id
        lastEpisodeNumber = sortNum
        val cur = attributionResult
        val subjectId = cur?.subjectId ?: lastSubjectId
        if (cur != null) {
            attributionResult = cur.copy(
                episodeId = ref.id,
                episodeSort = ref.sort,
                episodeTitle = ref.title.takeIf { it.isNotBlank() },
                conflict = false,
            )
        }
        if (session.media.persistHistory && !subjectId.isNullOrBlank()) {
            val title = cur?.subjectTitle.orEmpty()
            scope.launch(ioDispatcher) {
                bindingStore.save(
                    sourceId = source.sourceId,
                    mediaCacheKey = mediaCacheKey,
                    binding = CommentEpisodeBinding(
                        sourceId = source.sourceId,
                        subjectId = subjectId,
                        subjectTitle = title,
                        episodeId = ref.id,
                        episodeSort = ref.sort,
                        episodeTitle = ref.title.takeIf { it.isNotBlank() },
                        manual = true,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                    mediaKeyForIndex = session.media.mediaKey,
                )
            }
        }
    }

    private fun configureCommentPanel(
        subjectId: String?,
        episodeNumber: Long?,
        remoteEpisodeId: String? = null,
    ) {
        val uiState = commentUiState ?: return
        lastSubjectId = subjectId
        lastEpisodeNumber = episodeNumber
        lastRemoteEpisodeId = remoteEpisodeId
        val resolvedEpisode = episodeNumber?.takeIf { it > 0L } ?: 1L
        val localEpisode = LocalCommentEpisode(
            id = resolvedEpisode,
            number = resolvedEpisode,
            title = null,
            remoteEpisodeId = remoteEpisodeId?.takeIf { it.isNotBlank() },
        )
        uiState.configure(
            key = resolvedEpisode,
            subject = subjectId,
            episodes = listOf(localEpisode),
            active = activeSettings.featureEnabled && !subjectId.isNullOrBlank() && isCommentUiVisible,
            preferredEpisodeId = localEpisode.id,
            episodeOffset = session.media.metadataBag.episodeOffset?.toLong() ?: 0L,
        )
        commentConfigured = true
    }

    private fun resolveSeasonHint(signals: MediaIdentitySignals): Int? {
        val bag = session.media.metadataBag
        return bag.seriesTitle?.let(MediaIdentityParser::extractExplicitSeason)
            ?: signals.seasonHint
            ?: MediaIdentityParser.extractExplicitSeason(cleanedFileName)
            ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
    }

    private fun resolveEpisodeHint(signals: MediaIdentitySignals): Int? {
        if (signals.isSpecial || signals.episodeDecimalHint != null) return null
        val bag = session.media.metadataBag
        return bag.episodeNumber?.takeIf { it > 0 }
            ?: signals.episodeHint
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
    }

    private fun openSubjectPicker() {
        showSubjectPicker = true
        mutableHasActiveModal.value = true
    }

    private fun closeSubjectPicker() {
        showSubjectPicker = false
        mutableHasActiveModal.value = false
    }

    override fun requestCloseModal(): Boolean {
        if (showSubjectPicker) {
            closeSubjectPicker()
            return true
        }
        return false
    }

    @Composable
    override fun VideoOverlayContent(modifier: Modifier) {}

    @Composable
    override fun PortraitCompanionContent(modifier: Modifier) {
        val source = activeSource ?: return
        val uiState = commentUiState ?: return
        DisposableEffect(Unit) {
            portraitSurfaceMounted = true
            syncVisibility()
            onDispose {
                portraitSurfaceMounted = false
                syncVisibility()
            }
        }
        val collapsed by isPortraitCompanionCollapsed.collectAsStateWithLifecycle()
        val listState = rememberLazyListState()
        val summary = buildAttributionSummary(attributionResult)
        val mediaPolicy by source.mediaPolicyFlow.collectAsStateWithLifecycle()
        val enabledPairs = sourceRegistry.enabledSourcesOrdered(activeSettings).map { it.sourceId to sourceName(it) }
        EpisodeCommentPanel(
            state = uiState,
            configured = commentConfigured,
            listState = listState,
            expanded = !collapsed,
            onExpandedChange = { nextExpanded ->
                userToggledPortraitCollapse = true
                mutablePortraitCompanionCollapsed.value = !nextExpanded
                syncVisibility()
            },
            sourceDisplayName = sourceName(source),
            enabledSources = enabledPairs,
            activeSourceId = source.sourceId,
            onSwitchSource = { id -> scope.launch { switchSource(id) } },
            mediaPolicy = mediaPolicy,
            imagePipeline = imagePipeline,
            publishImage = publishImage,
            modifier = modifier,
            attributionSummary = summary,
            isManuallyCleared = isManuallyCleared,
            isLowConfidence = attributionResult?.isLowConfidence == true && !isManuallyCleared,
            attributionTimedOut = attributionTimedOut && !isManuallyCleared,
            suggestedCandidates = if (isManuallyCleared) emptyList() else attributionResult?.candidates.orEmpty(),
            onSelectSuggestedCandidate = { cand -> scope.launch { applyManualSubjectSelection(cand) } },
            isDrawer = false,
            isTv = false,
            collapsible = true,
            onChangeSubject = ::openSubjectPicker,
            onClearMatch = { scope.launch { applyManualClear() } },
            onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
            onRetryAttribution = { scope.launch { retryAttribution() } },
            onSelectRemoteEpisode = ::persistManualEpisodeSelection,
        )
    }

    @Composable
    override fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    ) {
        val source = activeSource ?: return
        val uiState = commentUiState ?: return
        DisposableEffect(Unit) {
            sideDrawerMounted = true
            syncVisibility()
            onDispose {
                sideDrawerMounted = false
                syncVisibility()
            }
        }
        val wrappedClose = {
            sideDrawerMounted = false
            syncVisibility()
            onClose()
        }
        val listState = rememberLazyListState()
        val summary = buildAttributionSummary(attributionResult)
        val mediaPolicy by source.mediaPolicyFlow.collectAsStateWithLifecycle()
        val enabledPairs = sourceRegistry.enabledSourcesOrdered(activeSettings).map { it.sourceId to sourceName(it) }
        EpisodeCommentPanel(
            state = uiState,
            configured = commentConfigured,
            listState = listState,
            expanded = true,
            onExpandedChange = {},
            sourceDisplayName = sourceName(source),
            enabledSources = enabledPairs,
            activeSourceId = source.sourceId,
            onSwitchSource = { id -> scope.launch { switchSource(id) } },
            mediaPolicy = mediaPolicy,
            imagePipeline = imagePipeline,
            publishImage = publishImage,
            modifier = modifier,
            attributionSummary = summary,
            isManuallyCleared = isManuallyCleared,
            isLowConfidence = attributionResult?.isLowConfidence == true && !isManuallyCleared,
            attributionTimedOut = attributionTimedOut && !isManuallyCleared,
            suggestedCandidates = if (isManuallyCleared) emptyList() else attributionResult?.candidates.orEmpty(),
            onSelectSuggestedCandidate = { cand -> scope.launch { applyManualSubjectSelection(cand) } },
            isDrawer = true,
            isTv = isTv,
            onChangeSubject = ::openSubjectPicker,
            onClearMatch = { scope.launch { applyManualClear() } },
            onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
            onRetryAttribution = { scope.launch { retryAttribution() } },
            onSelectRemoteEpisode = ::persistManualEpisodeSelection,
            onCloseDrawer = wrappedClose,
        )
    }

    @Composable
    override fun OverlayDialogsContent() {
        val source = activeSource ?: return
        if (showSubjectPicker) {
            val initialKeyword = session.signalBus.hints.value[StandardHintKeys.SERIES_TITLE]
                ?: session.media.metadataBag.seriesTitle
                ?: currentSignals.queryCandidates.firstOrNull()
                ?: currentSignals.seriesRoot
            CommentSubjectPickerDialog(
                source = source,
                sourceDisplayName = sourceName(source),
                initialKeyword = initialKeyword,
                isManuallyCleared = isManuallyCleared,
                initialCandidates = attributionResult?.candidates.orEmpty(),
                onConfirm = { candidate ->
                    closeSubjectPicker()
                    scope.launch { applyManualSubjectSelection(candidate) }
                },
                onClearMatch = {
                    closeSubjectPicker()
                    scope.launch { applyManualClear() }
                },
                onResetAutoMatch = {
                    closeSubjectPicker()
                    scope.launch { resetManualClearAndRematch() }
                },
                onDismiss = ::closeSubjectPicker,
                queryCandidates = currentSignals.queryCandidates,
                isTv = session.isTvDevice,
            )
        }
    }

    override fun release() {
        commentUiState?.deactivate()
        activeSourceScope.cancel()
        scope.cancel()
    }

    @Composable
    private fun buildAttributionSummary(result: CommentAttributionResult?): String? {
        if (result == null) return null
        if (result.isExplicitlyEmpty) return stringResource(R.string.cm_cleared_summary)
        if (result.isLowConfidence && result.subjectId.isNullOrBlank()) {
            return if (result.candidates.isNotEmpty()) stringResource(R.string.cm_low_confidence_summary) else null
        }
        val base = result.subjectTitle?.takeIf { it.isNotBlank() } ?: return null
        val epText = result.episodeSort?.let {
            val formatted = if (it % 1.0 == 0.0) it.toLong().toString() else it.toString()
            stringResource(R.string.cm_episode_number_short, formatted)
        }
        val core = listOfNotNull(base, epText).joinToString(" · ")
        return if (result.conflict) stringResource(R.string.cm_attribution_conflict, core) else core
    }

    companion object {
        const val DEFAULT_ATTRIBUTION_TIMEOUT_MS = 22_000L
    }
}
