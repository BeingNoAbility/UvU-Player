package io.github.beingnoability.uvuplayer.plugin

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
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.player.CommentSubjectPickerDialog
import io.github.beingnoability.uvuplayer.ui.player.DanmakuManualMatchDialog
import io.github.beingnoability.uvuplayer.ui.player.DanmakuQuickSettingsDialog
import io.github.beingnoability.uvuplayer.ui.settings.AnimePluginSettingsSection
import io.github.beingnoability.uvuplayer.ui.settings.DandanplayCredentialsDialog
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * 番剧弹幕与评论扩展插件（仅依赖 `:player-core-spi` + `:player-core-ui-kit` + `:plugin-anime-core`）：
 * 内部拆分为平台无关的 [EpisodeIdentityCoordinator]、[DanmakuSessionFeature]（`DanmakuSourceBackend`）
 * 与 [CommentSessionFeature]（`CommentSourceBackend`）三段协作组件，
 * 弹幕与评论开关、UI 入口、手动匹配及置空状态彻底解耦。
 */
class AnimePlayerExtension : PlayerExtension {
    override val id: String = "uvu.plugin.anime"
    override val displayName: String = "Danmaku & Bangumi Comments"
    override val shortDisplayName: String = "Danmaku & Comments"

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.anime_extension_display_name, displayName)

    override fun resolveShortDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.anime_extension_short_display_name, shortDisplayName)

    internal companion object {
        val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initMutex = Mutex()

        @Volatile
        var settingsStore: AnimePluginSettingsStore? = null

        @Volatile
        var keyValueStorage: FilePluginKeyValueStorage? = null

        @Volatile
        var manualMatchRepo: ManualMatchCacheRepository? = null

        @Volatile
        var attributionCacheRepo: BangumiAttributionCacheRepository? = null

        @Volatile
        var mediaKeyIndex: AnimePluginMediaKeyIndex? = null

        @Volatile
        var hostServices: ExtensionHostServices? = null

        suspend fun publishImage(
            displayName: String,
            mimeType: String,
            openInput: () -> InputStream,
        ): String {
            val services = requireNotNull(hostServices) { "AnimePlayerExtension host services not initialized" }
            return services.publishImage(displayName, mimeType, openInput)
        }

        fun hasDocumentPicker(): Boolean = hostServices?.hasDocumentPicker?.invoke() == true

        suspend fun clearAllCaches() {
            keyValueStorage?.clearAll()
        }
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostServices = services
        BangumiImagePools.configureHttpClientProvider(services.httpClientProvider)
        initMutex.withLock {
            if (settingsStore == null) {
                settingsStore = AnimePluginSettingsStore(services.storage, services.secretStorage, pluginScope)
            }
            val loadedSettings = settingsStore?.ensureLoaded()
            BangumiImagePools.configureProxyUrl(loadedSettings?.normalizedNetworkProxyUrl())
            BangumiImagePools.configureCustomTlsOrigins(
                loadedSettings?.bangumiDataSource?.insecureOriginUrls().orEmpty(),
            )

            if (keyValueStorage == null) {
                val kv = FilePluginKeyValueStorage(File(services.appFilesDir, "anime_plugin_cache.json"))
                keyValueStorage = kv
                manualMatchRepo = ManualMatchCacheRepository(kv)
                attributionCacheRepo = BangumiAttributionCacheRepository(kv)
                mediaKeyIndex = AnimePluginMediaKeyIndex(kv)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            io.github.beingnoability.uvuplayer.danmaku.render.AndroidAtlasDanmakuEngine.trimAllActiveMemory()
            pluginScope.launch {
                BangumiImagePools.clearAllMemoryCaches()
            }
        }
    }

    override fun onMediaHistoryRemoved(mediaKey: String) {
        pluginScope.launch {
            val index = mediaKeyIndex ?: return@launch
            val plan = index.consumeForRemovalPlan(mediaKey)
            plan.matchCacheKeys.forEach { manualMatchRepo?.clear(it) }
            plan.attributionCacheKeys.forEach { attributionCacheRepo?.clear(it) }
            // 仅清理无其他剧集共享且非手动绑定的目录级缓存（绝不误杀手动目录绑定）
            plan.unsharedFolderCacheKeys.forEach { folderKey ->
                manualMatchRepo?.clearFolderIfAuto(folderKey)
                attributionCacheRepo?.clearFolderIfAuto(folderKey)
            }
        }
    }

    override fun onMediaHistoryCleared() {
        pluginScope.launch { clearAllCaches() }
    }

    override fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = buildStorageCacheBuckets(
        title = context.localizedStringOrFallback(
            R.string.anime_cache_bucket_match_title,
            "Danmaku & Anime Match Cache",
        ),
        subtitle = context.localizedStringOrFallback(
            R.string.anime_cache_bucket_match_subtitle,
            "Auto-match and manual binding records (will re-match automatically after clearing)",
        ),
    )

    private fun buildStorageCacheBuckets(
        title: String,
        subtitle: String,
    ): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "anime_match_cache",
            title = title,
            subtitle = subtitle,
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { keyValueStorage?.sizeBytes() ?: 0L },
            clear = {
                clearAllCaches()
                BangumiImagePools.clearAllMemoryCaches()
            },
        ),
    )

    override suspend fun exportBackupData(includeSecrets: Boolean): ExtensionBackupData? {
        val store = settingsStore ?: return null
        val cacheSnapshot = keyValueStorage?.exportSnapshotJson()
        return store.exportBackupData(
            includeSecrets = includeSecrets,
            opaquePayloadJson = cacheSnapshot,
        )
    }

    override suspend fun importBackupData(data: ExtensionBackupData, includeSecrets: Boolean) {
        settingsStore?.importBackupData(data, includeSecrets)
        data.opaquePayloadJson?.let { raw ->
            keyValueStorage?.importSnapshotJson(raw)
        }
    }

    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
        val store = requireNotNull(settingsStore) { "AnimePlayerExtension has not completed initialize()" }
        val matchRepo = requireNotNull(manualMatchRepo)
        val attrRepo = requireNotNull(attributionCacheRepo)
        val index = requireNotNull(mediaKeyIndex)
        val services = requireNotNull(hostServices) { "AnimePlayerExtension is missing host services" }
        return AnimeExtensionSessionController(
            session = session,
            settingsStore = store,
            manualMatchRepo = matchRepo,
            attributionCacheRepo = attrRepo,
            mediaKeyIndex = index,
            services = services,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val store = settingsStore ?: return
        AnimePluginSettingsSection(
            settingsStore = store,
            isTv = isTv,
            showMessage = showMessage,
        )
    }
}

private class AnimeExtensionSessionController(
    private val session: ExtensionPlayerSession,
    private val settingsStore: AnimePluginSettingsStore,
    manualMatchRepo: ManualMatchCacheRepository,
    attributionCacheRepo: BangumiAttributionCacheRepository,
    mediaKeyIndex: AnimePluginMediaKeyIndex,
    private val services: ExtensionHostServices,
) : ExtensionSessionController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val identity = EpisodeIdentityCoordinator(session)

    private var activeSettings = settingsStore.state.value
    private var showQuickSettingsDialog by mutableStateOf(false)
    private var showManualMatchDialog by mutableStateOf(false)
    private var showCommentSubjectDialog by mutableStateOf(false)
    private var showDanmakuSourceSetupDialog by mutableStateOf(false)

    private var initialPipelineStarted = false
    private var siblingRerunDone = false
    private val pipelineMutex = Mutex()

    private val mutableHasActiveModal = MutableStateFlow(false)
    override val hasActiveModal: StateFlow<Boolean> = mutableHasActiveModal.asStateFlow()

    private val mutableControlActions = MutableStateFlow<List<ExtensionControlAction>>(emptyList())
    override val controlActions: StateFlow<List<ExtensionControlAction>> = mutableControlActions.asStateFlow()

    private val danmakuFeature = DanmakuSessionFeature(
        session = session,
        identity = identity,
        settingsStore = settingsStore,
        manualMatchRepo = manualMatchRepo,
        mediaKeyIndex = mediaKeyIndex,
        httpClientProvider = services.httpClientProvider,
        scope = scope,
        onStateChanged = ::syncControlActions,
    )

    private val commentFeature = CommentSessionFeature(
        session = session,
        identity = identity,
        settingsStore = settingsStore,
        attributionCacheRepo = attributionCacheRepo,
        mediaKeyIndex = mediaKeyIndex,
        httpClientProvider = services.httpClientProvider,
        scope = scope,
        isInitialPipelineStarted = { initialPipelineStarted },
        externalHintsProvider = {
            if (danmakuFeature.isManuallyCleared) {
                emptyMap()
            } else {
                danmakuFeature.enrichCrossSourceHints(danmakuFeature.buildBackend(activeSettings))
            }
        },
        onOpenSubjectPicker = { setCommentSubjectVisible(true) },
        onStateChanged = ::syncControlActions,
    )

    override val hasPortraitCompanion: StateFlow<Boolean> get() = commentFeature.hasPortraitCompanion
    override val isPortraitCompanionCollapsed: StateFlow<Boolean> get() = commentFeature.isPortraitCompanionCollapsed
    override val hasSideDrawer: StateFlow<Boolean> get() = commentFeature.hasSideDrawer

    override fun restorePortraitCompanionCollapsed(collapsed: Boolean) {
        commentFeature.restorePortraitCollapsed(collapsed)
    }

    init {
        syncControlActions()
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            initialPipelineStarted = true
            if (loaded.anyFeatureEnabled) {
                pipelineMutex.withLock {
                    runCoordinatedPipeline(loaded, allowAutoManualPrompt = true)
                }
            }
        }
        scope.launch {
            settingsStore.state.collect { updated ->
                applySettings(updated)
            }
        }
        scope.launch {
            var lastSiblings = session.media.siblingFileNames
            session.siblingFileNamesFlow.collect { updatedSiblings ->
                if (updatedSiblings.isEmpty() || updatedSiblings == lastSiblings) return@collect
                lastSiblings = updatedSiblings
                val semanticChanged = identity.updateSiblingsAndCheckSemanticChange(
                    updatedSiblings = updatedSiblings,
                    hasDanmakuEntries = danmakuFeature.entries.isNotEmpty(),
                    attributionConflict = commentFeature.attributionResult?.conflict == true,
                )
                if (siblingRerunDone || !initialPipelineStarted || !activeSettings.anyFeatureEnabled || !semanticChanged) {
                    return@collect
                }
                if (danmakuFeature.isLockedByHighConfidence ||
                    commentFeature.manualAttrEpoch > 0L ||
                    commentFeature.isManuallyCleared ||
                    showManualMatchDialog ||
                    showCommentSubjectDialog
                ) {
                    return@collect
                }
                pipelineMutex.withLock {
                    if (siblingRerunDone || !initialPipelineStarted || !activeSettings.anyFeatureEnabled) return@withLock
                    if (!danmakuFeature.isLockedByHighConfidence &&
                        commentFeature.manualAttrEpoch == 0L &&
                        !commentFeature.isManuallyCleared &&
                        !showManualMatchDialog &&
                        !showCommentSubjectDialog
                    ) {
                        siblingRerunDone = true
                        runCoordinatedPipeline(activeSettings, allowAutoManualPrompt = false)
                    }
                }
            }
        }
    }

    private fun applySettings(settings: AnimePluginSettings) {
        activeSettings = settings
        danmakuFeature.applySettings(settings)
        commentFeature.applySettings(settings)
        syncControlActions()
    }

    private suspend fun runCoordinatedPipeline(
        settings: AnimePluginSettings,
        allowAutoManualPrompt: Boolean,
    ) {
        val dmEpochAtStart = danmakuFeature.danmakuEpoch
        val dmBackend = if (settings.danmakuFeatureEnabled) danmakuFeature.buildBackend(settings) else null

        val dmOutcome = if (settings.danmakuFeatureEnabled) {
            danmakuFeature.runSidecarAndAutoMatch(settings, dmBackend)
        } else {
            DanmakuAutoMatchOutcome(matched = false)
        }

        if (danmakuFeature.danmakuEpoch != dmEpochAtStart) return

        var danmakuMatched = dmOutcome.matched
        val needAttributionNow =
            (settings.bangumiCommentsFeatureEnabled &&
                (commentFeature.isCommentUiVisible || commentFeature.isPortraitDefaultExpandedPhone)) ||
                (settings.danmakuFeatureEnabled &&
                    !danmakuMatched &&
                    !dmOutcome.suppressedByManualEmpty &&
                    dmOutcome.terminalError == null)

        if (needAttributionNow) {
            val dmHints = if (dmOutcome.matched) {
                danmakuFeature.enrichCrossSourceHints(dmBackend)
            } else {
                emptyMap()
            }
            val attribution = commentFeature.ensureAttribution(externalHints = dmHints)
            if (settings.danmakuFeatureEnabled &&
                dmBackend != null &&
                !danmakuMatched &&
                !dmOutcome.suppressedByManualEmpty &&
                dmOutcome.terminalError == null &&
                attribution != null &&
                !attribution.conflict &&
                !attribution.isExplicitlyEmpty
            ) {
                danmakuMatched = danmakuFeature.rescueFromExternalHints(
                    backend = dmBackend,
                    externalHints = attribution.crossSourceHints,
                    expectedEpoch = dmEpochAtStart,
                    showToast = settings.danmakuShowMatchToast,
                )
            }
        }

        if (settings.danmakuFeatureEnabled &&
            danmakuFeature.danmakuEpoch == dmEpochAtStart &&
            !danmakuMatched &&
            !dmOutcome.suppressedByManualEmpty
        ) {
            danmakuFeature.finishUnmatchedOutcome(
                settings = settings,
                backendConfigured = dmBackend != null && dmBackend.isConfigured,
                terminalError = dmOutcome.terminalError,
                allowAutoManualPrompt = allowAutoManualPrompt,
                suppressAutoManualPrompt = shouldSuppressAutoManualMatch(
                    metadataBag = identity.metadataBag,
                    attribution = commentFeature.attributionResult,
                ),
                onRequestManualMatchDialog = { setManualMatchVisible(true) },
            )
        }
    }

    private fun setQuickSettingsVisible(visible: Boolean) {
        showQuickSettingsDialog = visible
        syncHasActiveModal()
    }

    private fun setManualMatchVisible(visible: Boolean) {
        showManualMatchDialog = visible
        syncHasActiveModal()
    }

    private fun setCommentSubjectVisible(visible: Boolean) {
        showCommentSubjectDialog = visible
        syncHasActiveModal()
    }

    private fun setDanmakuSourceSetupVisible(visible: Boolean) {
        showDanmakuSourceSetupDialog = visible
        syncHasActiveModal()
    }

    private fun syncHasActiveModal() {
        mutableHasActiveModal.value =
            showQuickSettingsDialog || showManualMatchDialog || showCommentSubjectDialog || showDanmakuSourceSetupDialog
    }

    private fun syncControlActions() {
        val ctx = session.context
        val actions = buildList {
            if (activeSettings.danmakuFeatureEnabled) {
                val enabled = danmakuFeature.activeConfig.enabled
                add(
                    ExtensionControlAction(
                        actionId = "danmaku_toggle",
                        label = if (enabled) {
                            ctx.localizedStringOrFallback(R.string.anime_action_danmaku_disable, "Hide Danmaku")
                        } else {
                            ctx.localizedStringOrFallback(R.string.anime_action_danmaku_enable, "Show Danmaku")
                        },
                        shortLabel = if (enabled) {
                            ctx.localizedStringOrFallback(R.string.anime_action_danmaku_short_on, "Danmaku On")
                        } else {
                            ctx.localizedStringOrFallback(R.string.anime_action_danmaku_short_off, "Danmaku Off")
                        },
                        icon = ExtensionActionIcon.Danmaku,
                        active = enabled,
                        priority = 30,
                        placement = ExtensionActionPlacement.PRIMARY,
                        onClick = danmakuFeature::toggleOverlay,
                    ),
                )
                add(
                    ExtensionControlAction(
                        actionId = "danmaku_quick_settings",
                        label = ctx.localizedStringOrFallback(R.string.anime_action_danmaku_settings, "Danmaku Settings"),
                        shortLabel = ctx.localizedStringOrFallback(R.string.anime_action_danmaku_settings_short, "Danmaku Settings"),
                        icon = ExtensionActionIcon.Tune,
                        active = true,
                        priority = 20,
                        placement = ExtensionActionPlacement.PRIMARY,
                        onClick = { setQuickSettingsVisible(true) },
                    ),
                )
            }
            if (activeSettings.bangumiCommentsFeatureEnabled) {
                add(
                    ExtensionControlAction(
                        actionId = "bangumi_comments",
                        label = ctx.localizedStringOrFallback(
                            R.string.anime_action_episode_comments,
                            "Episode Comments",
                        ),
                        shortLabel = ctx.localizedStringOrFallback(
                            R.string.anime_action_bangumi_comments_short,
                            "Comments",
                        ),
                        icon = ExtensionActionIcon.Comment,
                        active = true,
                        highlighted = commentFeature.attributionResult?.conflict == true,
                        opensSideDrawer = true,
                        priority = 10,
                        placement = ExtensionActionPlacement.PRIMARY,
                        onClick = {},
                    ),
                )
            }
        }
        mutableControlActions.value = actions
    }

    override fun requestCloseModal(): Boolean = when {
        showDanmakuSourceSetupDialog -> {
            setDanmakuSourceSetupVisible(false)
            true
        }
        showCommentSubjectDialog -> {
            setCommentSubjectVisible(false)
            true
        }
        showManualMatchDialog -> {
            setManualMatchVisible(false)
            true
        }
        showQuickSettingsDialog -> {
            setQuickSettingsVisible(false)
            true
        }
        else -> false
    }

    @Composable
    override fun VideoOverlayContent(modifier: Modifier) {
        danmakuFeature.VideoOverlayContent(modifier)
    }

    @Composable
    override fun PortraitCompanionContent(modifier: Modifier) {
        commentFeature.PortraitCompanionContent(modifier)
    }

    @Composable
    override fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    ) {
        commentFeature.SideDrawerContent(isTv = isTv, onClose = onClose, modifier = modifier)
    }

    @Composable
    override fun OverlayDialogsContent() {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useQuickRightDrawer = session.isTvDevice || isLandscape
        val dmBackend = danmakuFeature.buildBackend(activeSettings)
        val renderQuickSettings: @Composable (Modifier) -> Unit = { panelModifier ->
            DanmakuQuickSettingsDialog(
                config = danmakuFeature.activeConfig,
                matchStatus = danmakuFeature.matchStatus,
                officialShiftSec = danmakuFeature.officialShiftSec.roundToInt(),
                backendReady = dmBackend != null && dmBackend.isConfigured,
                danmakuFeatureEnabled = activeSettings.danmakuFeatureEnabled,
                usingBuiltInGateway = activeSettings.dandanplayUseProxy,
                canImportLocalXml = services.hasDocumentPicker(),
                loadedCount = danmakuFeature.entries.size,
                isTv = session.isTvDevice,
                modifier = panelModifier,
                onConfigChange = danmakuFeature::updateConfig,
                onOpenManualMatch = {
                    setQuickSettingsVisible(false)
                    setManualMatchVisible(true)
                },
                onClearMatch = {
                    scope.launch { danmakuFeature.applyManualClear() }
                },
                onResetAutoMatch = {
                    scope.launch { danmakuFeature.resetManualClearAndRematch() }
                },
                onImportLocalXml = {
                    setQuickSettingsVisible(false)
                    session.pickLocalExternalFile(arrayOf("*/*")) { path ->
                        danmakuFeature.importLocalXmlFile(path)
                    }
                },
                onOpenSourceSetup = {
                    setQuickSettingsVisible(false)
                    setDanmakuSourceSetupVisible(true)
                },
                onDismiss = { setQuickSettingsVisible(false) },
            )
        }
        if (useQuickRightDrawer) {
            AnimatedVisibility(
                visible = showQuickSettingsDialog,
                enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
                modifier = Modifier.fillMaxSize(),
            ) {
                renderQuickSettings(
                    Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                )
            }
        } else if (showQuickSettingsDialog) {
            renderQuickSettings(Modifier)
        }

        if (showDanmakuSourceSetupDialog) {
            DandanplayCredentialsDialog(
                initialUseProxy = false,
                initialAppId = activeSettings.dandanplayAppId,
                initialAppSecret = activeSettings.dandanplayAppSecret,
                initialBaseUrl = activeSettings.dandanplayBaseUrl,
                initialAllowInsecureTls = activeSettings.dandanplayAllowInsecureTls,
                onSave = { useProxy, appId, appSecret, baseUrl, allowInsecureTls ->
                    setDanmakuSourceSetupVisible(false)
                    scope.launch {
                        settingsStore.update {
                            it.copy(
                                dandanplayUseProxy = useProxy,
                                dandanplayAppId = appId,
                                dandanplayAppSecret = appSecret,
                                dandanplayBaseUrl = baseUrl,
                                dandanplayAllowInsecureTls = allowInsecureTls,
                            )
                        }
                        session.showToast(
                            session.context.localizedStringOrFallback(
                                R.string.anime_toast_dandan_config_updated,
                                "Dandanplay settings updated, re-matching…",
                            ),
                        )
                        pipelineMutex.withLock {
                            runCoordinatedPipeline(settingsStore.state.value, allowAutoManualPrompt = false)
                        }
                    }
                },
                onDismiss = { setDanmakuSourceSetupVisible(false) },
            )
        }

        if (showManualMatchDialog && dmBackend != null) {
            val initialKeyword = identity.currentSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: MediaIdentityParser.cleanSearchKeyword(identity.cleanedFileName)
            DanmakuManualMatchDialog(
                backend = dmBackend,
                initialKeyword = initialKeyword,
                isManuallyCleared = danmakuFeature.isManuallyCleared,
                queryCandidates = identity.currentSignals.queryCandidates,
                episodeHint = identity.metadataBag.episodeNumber ?: identity.currentSignals.episodeHint,
                isTv = session.isTvDevice,
                onConfirm = { sel ->
                    setManualMatchVisible(false)
                    scope.launch {
                        danmakuFeature.applyManualMatchSelection(dmBackend, sel)
                    }
                },
                onClearMatch = {
                    setManualMatchVisible(false)
                    scope.launch {
                        danmakuFeature.applyManualClear()
                    }
                },
                onResetAutoMatch = {
                    setManualMatchVisible(false)
                    scope.launch {
                        danmakuFeature.resetManualClearAndRematch()
                    }
                },
                onDismiss = { setManualMatchVisible(false) },
            )
        }

        if (showCommentSubjectDialog) {
            val initialKeyword = commentFeature.attributionResult?.subjectTitle
                ?.takeIf { it.isNotBlank() }
                ?: identity.currentSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: MediaIdentityParser.cleanSearchKeyword(identity.cleanedFileName)
            CommentSubjectPickerDialog(
                backend = commentFeature.commentBackend,
                initialKeyword = initialKeyword,
                isManuallyCleared = commentFeature.isManuallyCleared,
                initialCandidates = commentFeature.attributionResult?.candidates.orEmpty(),
                queryCandidates = identity.currentSignals.queryCandidates,
                isTv = session.isTvDevice,
                onConfirm = { candidate: CommentSubjectCandidate ->
                    setCommentSubjectVisible(false)
                    scope.launch {
                        commentFeature.applyManualSubjectSelection(candidate)
                    }
                },
                onClearMatch = {
                    setCommentSubjectVisible(false)
                    scope.launch {
                        commentFeature.applyManualClear()
                    }
                },
                onResetAutoMatch = {
                    setCommentSubjectVisible(false)
                    scope.launch {
                        commentFeature.resetManualClearAndRematch()
                    }
                },
                onDismiss = { setCommentSubjectVisible(false) },
            )
        }
    }

    override fun onKeyEvent(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CAPTIONS,
        KeyEvent.KEYCODE_D,
        -> {
            if (activeSettings.danmakuFeatureEnabled) {
                danmakuFeature.toggleOverlay()
                true
            } else {
                false
            }
        }
        else -> false
    }

    override fun release() {
        commentFeature.release()
        scope.cancel()
    }
}
