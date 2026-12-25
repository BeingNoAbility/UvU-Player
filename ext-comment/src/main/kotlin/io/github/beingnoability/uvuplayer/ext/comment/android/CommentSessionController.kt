package io.github.beingnoability.uvuplayer.ext.comment.android

import android.content.res.Configuration
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentMediaContext
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentPanelCallbacks
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentPanelState
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentSubjectPickerDialog
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentUiState
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.EpisodeCommentPanel
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.LocalCommentEpisode
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.formatCommentAttributionSummary
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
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
import kotlinx.coroutines.CancellationException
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
import java.io.InputStream
import java.util.Locale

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
        scope.launch { settingsStore.state.collect(::applySettings) }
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
        val enabled = settings.featureEnabled && activeSource != null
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
        } else emptyList()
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
        if (!settings.featureEnabled || activeSource == null) commentUiState?.deactivate() else syncVisibility()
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
        clearInFlightAttribution()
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

    private suspend fun clearInFlightAttribution() {
        inFlightMutex.withLock {
            inFlightAttribution?.deferred?.complete(null)
            inFlightAttribution = null
        }
    }

    /** 共享在途归属解析（按 `(sourceId, attributionEpoch)` 严格校验去重，避免切源/重置复用陈旧在途任务导致永久转圈）。 */
    suspend fun ensureAttribution(waitForColdStartSignals: Boolean = false): CommentAttributionResult? {
        val source = activeSource ?: return null
        val startEpoch = attributionEpoch
        val (entry, isOwner) = inFlightMutex.withLock {
            val existing = inFlightAttribution
            if (existing != null && !existing.deferred.isCompleted &&
                existing.sourceId == source.sourceId && existing.epoch == startEpoch
            ) {
                existing to false
            } else {
                val created = InFlightAttribution(source.sourceId, startEpoch, CompletableDeferred())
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
            if (t is CancellationException) throw t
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
        val signals = currentSignals
        val epHint = resolveCommentEpisodeHint(session.media.metadataBag, signals, cleanedFileName)
        tryResolveLocalAnchor(source, startEpoch, epHint)?.let { return it }

        val resolvedAttempt = executeRemoteAttribution(source, signals, waitForColdStartSignals)
        if (attributionEpoch != startEpoch) return attributionResult
        return commitRemoteAttribution(source, resolvedAttempt, startEpoch, epHint)
    }

    private suspend fun tryResolveLocalAnchor(
        source: CommentSource,
        startEpoch: Long,
        epHint: Int?,
    ): CommentAttributionResult? {
        // Tier 1: 域级 MANUAL_EMPTY 哨兵零 HTTP 短路（无痕态 persistHistory=false 读写双隔离）
        val domainEmpty = if (session.media.persistHistory) {
            withContext(ioDispatcher) { bindingStore.isDomainExplicitlyEmpty(mediaCacheKey) }
        } else false
        if (domainEmpty) {
            val emptyRes = emptyCommentAttributionResult(source.sourceId, CommentAttributionOrigin.MANUAL_EMPTY)
            applyAttributionResult(emptyRes, startEpoch, fallbackEpisode = null)
            return emptyRes
        }

        // Tier 2: 单源本地持久化绑定缓存（手动绑定优先；自动缓存受 TTL 保护；无痕态跳过读盘）
        val cached = if (session.media.persistHistory) {
            withContext(ioDispatcher) { bindingStore.load(source.sourceId, mediaCacheKey) }
        } else null
        if (cached != null && !cached.explicitlyEmpty && cached.subjectId.isNotBlank() &&
            (cached.manual || !session.media.metadataBag.hasStructuredIdentifiers)
        ) {
            val cachedRes = cached.toCachedAttributionResult(source.sourceId)
            applyAttributionResult(cachedRes, startEpoch, fallbackEpisode = epHint?.toLong())
            return cachedRes
        }
        return null
    }

    private suspend fun executeRemoteAttribution(
        source: CommentSource,
        signals: MediaIdentitySignals,
        waitForColdStartSignals: Boolean,
    ): Result<CommentAttributionResult>? {
        if (waitForColdStartSignals && coldStartSignalWaitMs > 0L && session.signalBus.hints.value.isEmpty()) {
            withTimeoutOrNull(coldStartSignalWaitMs) { session.signalBus.hints.first { it.isNotEmpty() } }
        }
        val ctx = buildRemoteCommentAttributionContext(
            mediaCacheKey = mediaCacheKey,
            cleanedFileName = cleanedFileName,
            signals = signals,
            bag = session.media.metadataBag,
            busHints = session.signalBus.hints.value,
            folderCacheKey = folderCacheKey,
        )
        return withContext(ioDispatcher) {
            withTimeoutOrNull(attributionTimeoutMs) { runSuspendCatching { source.resolveAttribution(ctx) } }
        }
    }

    private suspend fun commitRemoteAttribution(
        source: CommentSource,
        resolvedAttempt: Result<CommentAttributionResult>?,
        startEpoch: Long,
        epHint: Int?,
    ): CommentAttributionResult? {
        if (resolvedAttempt == null || resolvedAttempt.isFailure) {
            val terminal = emptyCommentAttributionResult(source.sourceId, CommentAttributionOrigin.NONE, MatchConfidence.LOW)
            attributionTimedOut = true
            applyAttributionResult(terminal, startEpoch, fallbackEpisode = null)
            return terminal
        }

        val resolved = resolvedAttempt.getOrNull()
        attributionTimedOut = false
        // 低置信度/冲突按未命中静音：不拉评论、不落盘、不广播 SessionSignalBus、不写 MANUAL_EMPTY
        if (resolved != null && resolved.isLowConfidence) {
            val muted = resolved.copy(
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = null,
                confidence = MatchConfidence.LOW,
                publishedHints = emptyMap(),
            )
            applyAttributionResult(muted, startEpoch, fallbackEpisode = null)
            return muted
        }

        val resolvedSubjectId = resolved?.subjectId?.takeIf { it.isNotBlank() }
        if (resolved != null && resolvedSubjectId != null) {
            persistEpisodeBinding(
                CommentEpisodeBinding(
                    sourceId = source.sourceId,
                    subjectId = resolvedSubjectId,
                    subjectTitle = resolved.subjectTitle.orEmpty(),
                    episodeId = resolved.episodeId,
                    episodeSort = resolved.episodeSort,
                    episodeTitle = resolved.episodeTitle,
                    manual = false,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
        if (resolved != null && resolved.publishedHints.isNotEmpty()) {
            session.signalBus.publish(source.sourceId, resolved.publishedHints)
        }
        applyAttributionResult(resolved, startEpoch, fallbackEpisode = epHint?.toLong())
        return resolved
    }

    private suspend fun persistEpisodeBinding(binding: CommentEpisodeBinding) {
        if (!session.media.persistHistory) return
        withContext(ioDispatcher) {
            bindingStore.save(binding.sourceId, mediaCacheKey, binding, mediaKeyForIndex = session.media.mediaKey)
        }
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
        val epHint = resolveCommentEpisodeHint(session.media.metadataBag, signals, cleanedFileName)
        val res = withContext(ioDispatcher) {
            runSuspendCatching {
                source.resolveAttribution(
                    CommentAttributionContext(
                        mediaCacheKey = mediaCacheKey,
                        fileName = cleanedFileName,
                        signals = signals,
                        episodeHint = epHint,
                        seasonHint = resolveCommentSeasonHint(session.media.metadataBag, signals, cleanedFileName),
                        manualSubjectId = candidate.subjectId,
                        folderCacheKey = folderCacheKey,
                    ),
                )
            }
        }
        if (attributionEpoch != manualEpochNow) return
        val updated = res.getOrElse {
            session.showToast(session.context.localizedStringOrFallback(R.string.cm_toast_bind_failed, "Failed to bind comment subject"))
            return
        }
        persistEpisodeBinding(
            CommentEpisodeBinding(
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
        )
        if (updated.publishedHints.isNotEmpty()) session.signalBus.publish(source.sourceId, updated.publishedHints)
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
            withContext(ioDispatcher) { bindingStore.saveDomainExplicitEmpty(mediaCacheKey, mediaKeyForIndex = session.media.mediaKey) }
        }
        if (attributionEpoch != clearEpoch) return
        attributionTimedOut = false
        attributionResult = emptyCommentAttributionResult(source.sourceId, CommentAttributionOrigin.MANUAL_EMPTY)
        configureCommentPanel(subjectId = null, episodeNumber = null, remoteEpisodeId = null)
        session.showToast(session.context.localizedStringOrFallback(R.string.cm_toast_cleared, "Set to no comments for this episode"))
    }

    private fun resetStateForReattribution() {
        attributionTimedOut = false
        attributionResult = null
        commentConfigured = false
        commentUiState?.deactivate()
    }

    /** 解除域级置空锁并重新自动匹配当前评论源。 */
    suspend fun resetManualClearAndRematch() {
        val source = activeSource ?: return
        val resetEpoch = ++attributionEpoch
        manualEpoch = 0L
        hintRescueDone = false
        clearInFlightAttribution()
        if (session.media.persistHistory) {
            withContext(ioDispatcher) {
                bindingStore.clearDomainExplicitEmpty(mediaCacheKey)
                bindingStore.clear(source.sourceId, mediaCacheKey)
            }
        }
        withContext(ioDispatcher) { runSuspendCatching { source.resetTransientHealth() } }
        if (attributionEpoch != resetEpoch) return
        resetStateForReattribution()
        session.showToast(session.context.localizedStringOrFallback(R.string.cm_toast_reset_auto, "Restoring automatic comment match…"))
        ensureAttribution(waitForColdStartSignals = false)
    }

    /** 识别超时或网络恢复后手动重新触发当前评论源自动归属（不清除域级置空锁，并重置源瞬时熔断状态）。 */
    suspend fun retryAttribution() {
        val source = activeSource ?: return
        if (isManuallyCleared) return
        val retryEpoch = ++attributionEpoch
        clearInFlightAttribution()
        withContext(ioDispatcher) { runSuspendCatching { source.resetTransientHealth() } }
        if (attributionEpoch != retryEpoch) return
        resetStateForReattribution()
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
        if (!subjectId.isNullOrBlank()) {
            val binding = CommentEpisodeBinding(
                sourceId = source.sourceId,
                subjectId = subjectId,
                subjectTitle = cur?.subjectTitle.orEmpty(),
                episodeId = ref.id,
                episodeSort = ref.sort,
                episodeTitle = ref.title.takeIf { it.isNotBlank() },
                manual = true,
                updatedAtMs = System.currentTimeMillis(),
            )
            scope.launch { persistEpisodeBinding(binding) }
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
    private fun buildPanelState(
        source: CommentSource,
        uiState: CommentUiState,
        mediaPolicy: CommentMediaPolicy,
        expanded: Boolean,
        isDrawer: Boolean,
        isTv: Boolean,
    ): CommentPanelState = CommentPanelState(
        uiState = uiState,
        configured = commentConfigured,
        expanded = expanded,
        sourceDisplayName = sourceName(source),
        enabledSources = sourceRegistry.enabledSourcesOrdered(activeSettings).map { it.sourceId to sourceName(it) },
        activeSourceId = source.sourceId,
        media = CommentMediaContext(source.sourceId, mediaPolicy, imagePipeline, publishImage, isTv),
        attributionSummary = formatCommentAttributionSummary(attributionResult),
        isManuallyCleared = isManuallyCleared,
        isLowConfidence = attributionResult?.isLowConfidence == true && !isManuallyCleared,
        attributionTimedOut = attributionTimedOut && !isManuallyCleared,
        suggestedCandidates = if (isManuallyCleared) emptyList() else attributionResult?.candidates.orEmpty(),
        isDrawer = isDrawer,
        isTv = isTv,
        collapsible = !isDrawer,
    )

    private fun buildPanelCallbacks(
        onExpandedChange: (Boolean) -> Unit = {},
        onCloseDrawer: (() -> Unit)? = null,
    ): CommentPanelCallbacks = CommentPanelCallbacks(
        onExpandedChange = onExpandedChange,
        onSwitchSource = { id -> scope.launch { switchSource(id) } },
        onSelectSuggestedCandidate = { cand -> scope.launch { applyManualSubjectSelection(cand) } },
        onChangeSubject = ::openSubjectPicker,
        onClearMatch = { scope.launch { applyManualClear() } },
        onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
        onRetryAttribution = { scope.launch { retryAttribution() } },
        onSelectRemoteEpisode = ::persistManualEpisodeSelection,
        onCloseDrawer = onCloseDrawer,
    )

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
        val mediaPolicy by source.mediaPolicyFlow.collectAsStateWithLifecycle()
        EpisodeCommentPanel(
            panelState = buildPanelState(source, uiState, mediaPolicy, expanded = !collapsed, isDrawer = false, isTv = false),
            callbacks = buildPanelCallbacks(
                onExpandedChange = { nextExpanded ->
                    userToggledPortraitCollapse = true
                    mutablePortraitCompanionCollapsed.value = !nextExpanded
                    syncVisibility()
                },
            ),
            listState = listState,
            modifier = modifier,
        )
    }

    @Composable
    override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) {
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
        val listState = rememberLazyListState()
        val mediaPolicy by source.mediaPolicyFlow.collectAsStateWithLifecycle()
        EpisodeCommentPanel(
            panelState = buildPanelState(source, uiState, mediaPolicy, expanded = true, isDrawer = true, isTv = isTv),
            callbacks = buildPanelCallbacks(
                onCloseDrawer = {
                    sideDrawerMounted = false
                    syncVisibility()
                    onClose()
                },
            ),
            listState = listState,
            modifier = modifier,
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

    companion object {
        const val DEFAULT_ATTRIBUTION_TIMEOUT_MS = 22_000L
    }
}
