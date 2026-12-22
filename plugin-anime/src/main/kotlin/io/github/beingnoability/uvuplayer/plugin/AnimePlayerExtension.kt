package io.github.beingnoability.uvuplayer.plugin

import android.content.ComponentCallbacks2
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCatalogApi
import io.github.beingnoability.uvuplayer.bangumi.BangumiEndpointConfig
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayEndpoint
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayRequestGate
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionRequest
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionResult
import io.github.beingnoability.uvuplayer.bangumi.StandaloneBangumiAttributionResolver
import io.github.beingnoability.uvuplayer.bangumi.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.bangumi.extractBangumiSubjectIdFromUrl
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentApi
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProvider
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.render.AndroidAtlasDanmakuEngine
import io.github.beingnoability.uvuplayer.danmaku.render.DanmakuLayer
import io.github.beingnoability.uvuplayer.danmaku.source.BiliXmlSource
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatcher
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayApi
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayHttpException
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayProxyConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplaySourceProvider
import io.github.beingnoability.uvuplayer.danmaku.source.FolderDanmakuBinding
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.danmaku.source.canWriteFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.danmaku.source.danmakuManualCacheKey
import io.github.beingnoability.uvuplayer.danmaku.source.shouldUseFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.domain.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.MediaMetadataPriorityTier
import io.github.beingnoability.uvuplayer.extension.PREFIX_HASH_MAX_BYTES
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.ui.player.DanmakuQuickSettingsDialog
import io.github.beingnoability.uvuplayer.ui.player.ManualBangumiSubjectDialog
import io.github.beingnoability.uvuplayer.ui.player.ManualMatchDialog
import io.github.beingnoability.uvuplayer.ui.posterwall.BangumiCommentUiState
import io.github.beingnoability.uvuplayer.ui.posterwall.BangumiEpisodeCommentPanel
import io.github.beingnoability.uvuplayer.ui.posterwall.LocalCommentEpisode
import io.github.beingnoability.uvuplayer.ui.settings.AnimePluginSettingsSection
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
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

class AnimePlayerExtension : PlayerExtension {
    override val id: String = "uvu.plugin.anime"
    override val displayName: String = "弹幕与 Bangumi 番剧评论"

    private companion object {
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
        var hostHttpClientProvider: ExtensionHttpClientProvider? = null

        suspend fun clearAllCaches() {
            keyValueStorage?.clearAll()
        }
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostHttpClientProvider = services.httpClientProvider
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
            AndroidAtlasDanmakuEngine.trimAllActiveMemory()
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

    override fun storageCacheBuckets(): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "anime_match_cache",
            title = "弹幕与番剧匹配缓存",
            subtitle = "自动匹配与手动绑定记录（清理后重新自动匹配）",
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { keyValueStorage?.sizeBytes() ?: 0L },
            clear = {
                clearAllCaches()
                BangumiImagePools.clearAllMemoryCaches()
            },
        ),
    )

    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
        val store = requireNotNull(settingsStore) { "AnimePlayerExtension 尚未完成 initialize" }
        val matchRepo = requireNotNull(manualMatchRepo)
        val attrRepo = requireNotNull(attributionCacheRepo)
        val index = requireNotNull(mediaKeyIndex)
        val httpProvider = requireNotNull(hostHttpClientProvider) { "AnimePlayerExtension 缺少宿主 HttpClientProvider" }
        return AnimeExtensionSessionController(
            session = session,
            settingsStore = store,
            manualMatchRepo = matchRepo,
            attributionCacheRepo = attrRepo,
            mediaKeyIndex = index,
            httpClientProvider = httpProvider,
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

internal sealed interface DanmakuMatchStatus {
    data object Idle : DanmakuMatchStatus
    data object Matching : DanmakuMatchStatus
    data class Matched(
        val method: DanmakuMatchMethod,
        val animeTitle: String,
        val episodeTitle: String,
        val count: Int,
    ) : DanmakuMatchStatus
    data object NoMatch : DanmakuMatchStatus
    data class NetworkError(val detail: String) : DanmakuMatchStatus
    data class RateLimited(val retryAfterSec: Long?) : DanmakuMatchStatus
    data class AuthError(val detail: String) : DanmakuMatchStatus
}

private class AnimeExtensionSessionController(
    private val session: ExtensionPlayerSession,
    private val settingsStore: AnimePluginSettingsStore,
    private val manualMatchRepo: ManualMatchCacheRepository,
    private val attributionCacheRepo: BangumiAttributionCacheRepository,
    private val mediaKeyIndex: AnimePluginMediaKeyIndex,
    private val httpClientProvider: ExtensionHttpClientProvider,
) : ExtensionSessionController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var entries by mutableStateOf<List<DanmakuEntry>>(emptyList())
    private var showQuickSettingsDialog by mutableStateOf(false)
    private var showManualMatchDialog by mutableStateOf(false)
    private var showBangumiSubjectDialog by mutableStateOf(false)
    private var commentConfigured by mutableStateOf(false)
    private var attributionResult by mutableStateOf<StandaloneAttributionResult?>(null)
    private var danmakuMatchStatus by mutableStateOf<DanmakuMatchStatus>(DanmakuMatchStatus.Idle)

    /** 单集会话态弹幕时间偏移（初始化为官方 `match.shift`，绝不写入全局设置跨番污染）。 */
    private var sessionTimeOffsetSec by mutableStateOf(0.0)
    private var officialShiftSec by mutableStateOf(0.0)

    private val mutableHasPortraitCompanion = MutableStateFlow(false)
    override val hasPortraitCompanion: StateFlow<Boolean> = mutableHasPortraitCompanion.asStateFlow()

    private val mutablePortraitCompanionCollapsed =
        MutableStateFlow(!settingsStore.state.value.portraitCommentsDefaultExpanded)
    override val isPortraitCompanionCollapsed: StateFlow<Boolean> = mutablePortraitCompanionCollapsed.asStateFlow()

    override fun restorePortraitCompanionCollapsed(collapsed: Boolean) {
        userToggledPortraitCollapse = true
        mutablePortraitCompanionCollapsed.value = collapsed
        syncCommentVisibility()
    }

    private var userToggledPortraitCollapse = false
    private var portraitSurfaceMounted = false
    private var sideDrawerMounted = false
    private var lastCommentSubjectId: Long? = null
    private var lastCommentEpisodeNumber: Long? = null
    private var lastCommentRemoteEpisodeId: Long? = null

    private val isCommentUiVisible: Boolean
        get() = (portraitSurfaceMounted && !mutablePortraitCompanionCollapsed.value) || sideDrawerMounted

    private val isPortraitDefaultExpandedPhone: Boolean
        get() = !session.isTvDevice &&
            !mutablePortraitCompanionCollapsed.value &&
            session.context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE

    private val mutableHasSideDrawer = MutableStateFlow(false)
    override val hasSideDrawer: StateFlow<Boolean> = mutableHasSideDrawer.asStateFlow()

    private val mutableHasActiveModal = MutableStateFlow(false)
    override val hasActiveModal: StateFlow<Boolean> = mutableHasActiveModal.asStateFlow()

    private val mutableControlActions = MutableStateFlow<List<ExtensionControlAction>>(emptyList())
    override val controlActions: StateFlow<List<ExtensionControlAction>> = mutableControlActions.asStateFlow()

    private var activeSettings = settingsStore.state.value
    private var activeConfig by mutableStateOf(activeSettings.toDanmakuConfig(isTv = session.isTvDevice))
    private var endpoints by mutableStateOf(activeSettings.bangumiDataSource.endpoints())
    private var activeProxyUrl by mutableStateOf(activeSettings.normalizedNetworkProxyUrl())
    private var activeBangumiInsecureOrigins by mutableStateOf(activeSettings.bangumiDataSource.insecureOriginUrls())
    private var activeDandanInsecureOrigins by mutableStateOf(activeSettings.dandanplayInsecureOriginUrls())

    private fun setQuickSettingsVisible(visible: Boolean) {
        showQuickSettingsDialog = visible
        syncHasActiveModal()
    }

    private fun setManualMatchVisible(visible: Boolean) {
        showManualMatchDialog = visible
        syncHasActiveModal()
    }

    private fun setBangumiSubjectVisible(visible: Boolean) {
        showBangumiSubjectDialog = visible
        syncHasActiveModal()
    }

    private fun syncHasActiveModal() {
        mutableHasActiveModal.value = showQuickSettingsDialog || showManualMatchDialog || showBangumiSubjectDialog
    }

    private fun syncControlActions() {
        val actions = buildList {
            add(
                ExtensionControlAction(
                    actionId = "danmaku_toggle",
                    label = if (activeConfig.enabled) "关闭弹幕" else "开启弹幕",
                    shortLabel = if (activeConfig.enabled) "弹幕开" else "弹幕关",
                    icon = ExtensionActionIcon.DANMAKU,
                    active = activeConfig.enabled,
                    onClick = ::toggleDanmakuOverlay,
                ),
            )
            add(
                ExtensionControlAction(
                    actionId = "danmaku_quick_settings",
                    label = "弹幕设置",
                    shortLabel = "弹幕设置",
                    icon = ExtensionActionIcon.TUNE,
                    active = true,
                    onClick = { setQuickSettingsVisible(true) },
                ),
            )
            if (activeSettings.recognizeAnime) {
                add(
                    ExtensionControlAction(
                        actionId = "bangumi_comments",
                        label = "本集 Bangumi 评论",
                        shortLabel = "评论",
                        icon = ExtensionActionIcon.COMMENT,
                        active = true,
                        highlighted = attributionResult?.conflict == true,
                        opensSideDrawer = true,
                        onClick = {},
                    ),
                )
            }
        }
        mutableControlActions.value = actions
    }

    override fun requestCloseModal(): Boolean = when {
        showBangumiSubjectDialog -> {
            setBangumiSubjectVisible(false)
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

    private val dandanApi: DandanplayApi?
        get() = buildDandanApi(activeSettings)

    private var commentProvider = buildCommentProvider(
        endpoints,
        activeSettings.recognizeAnime,
        activeProxyUrl,
        activeBangumiInsecureOrigins,
    )
    private var catalogApi = buildCatalogApi(endpoints, activeProxyUrl, activeBangumiInsecureOrigins)
    private var commentUiState by mutableStateOf(BangumiCommentUiState(commentProvider, scope))
    private var attributionEpoch: Long = 0L
    private var danmakuEpoch: Long = 0L
    private var manualDanmakuEpoch: Long = 0L
    private var manualAttrEpoch: Long = 0L
    private var currentDanmakuMatchMethod: DanmakuMatchMethod? = null
    private var currentDandanAnimeTitle: String? = null
    private var currentDandanAnimeId: Long? = null
    private var currentDandanBangumiUrl: String? = null
    private var attributionInFlight = false
    private var initialPipelineStarted = false
    private var siblingRerunDone = false
    private val pipelineMutex = Mutex()

    private val cleanedFileName: String = session.media.fileName
        .takeIf { it.isNotBlank() }
        ?: decodeUrlComponentPreservingPlus(
            session.media.urlOrPath.substringBefore('#').substringBefore('?').substringAfterLast('/'),
        )

    private var currentSignals: MediaIdentitySignals = MediaIdentityParser.parse(
        fileName = cleanedFileName,
        logicalPath = session.media.logicalPath,
        siblingFileNames = session.media.siblingFileNames,
    )

    private val folderCacheKey: String? = buildScopedFolderCacheKey(
        sourceScope = resolveSourceScope(session.media.sourceProviderId, session.media.mediaKey),
        normalizedParentDir = currentSignals.normalizedParentDir,
    )

    init {
        syncControlActions()
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            initialPipelineStarted = true
            if (loaded.recognizeAnime) {
                pipelineMutex.withLock {
                    runAutoMatchAndAttribution(loaded, allowAutoManualPrompt = true)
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
                val prev = currentSignals
                val next = MediaIdentityParser.parse(
                    fileName = cleanedFileName,
                    logicalPath = session.media.logicalPath,
                    siblingFileNames = updatedSiblings,
                )
                currentSignals = next
                if (siblingRerunDone || !initialPipelineStarted || !activeSettings.recognizeAnime) return@collect
                val lockedByHighConfidence = currentDanmakuMatchMethod in setOf(
                    DanmakuMatchMethod.MANUAL,
                    DanmakuMatchMethod.BILI_XML,
                    DanmakuMatchMethod.HASH,
                )
                if (lockedByHighConfidence ||
                    manualDanmakuEpoch > 0L ||
                    manualAttrEpoch > 0L ||
                    showManualMatchDialog ||
                    showBangumiSubjectDialog
                ) {
                    return@collect
                }
                val nextSiblingMin = next.siblingMinEpisode
                val semanticChanged = (nextSiblingMin != null && nextSiblingMin > 1 && nextSiblingMin != prev.siblingMinEpisode) ||
                    (next.isHeterogeneousFolder != prev.isHeterogeneousFolder) ||
                    (entries.isEmpty() && next.regularSiblingCount != prev.regularSiblingCount) ||
                    (attributionResult?.conflict == true)
                if (!semanticChanged) return@collect
                pipelineMutex.withLock {
                    if (siblingRerunDone || !initialPipelineStarted || !activeSettings.recognizeAnime) return@withLock
                    val lockedNow = currentDanmakuMatchMethod in setOf(
                        DanmakuMatchMethod.MANUAL,
                        DanmakuMatchMethod.BILI_XML,
                        DanmakuMatchMethod.HASH,
                    )
                    val stillSemanticChanged = (nextSiblingMin != null && nextSiblingMin > 1 && nextSiblingMin != prev.siblingMinEpisode) ||
                        (next.isHeterogeneousFolder != prev.isHeterogeneousFolder) ||
                        (entries.isEmpty() && next.regularSiblingCount != prev.regularSiblingCount) ||
                        (attributionResult?.conflict == true)
                    if (!lockedNow && stillSemanticChanged &&
                        manualDanmakuEpoch == 0L &&
                        manualAttrEpoch == 0L &&
                        !showManualMatchDialog &&
                        !showBangumiSubjectDialog
                    ) {
                        siblingRerunDone = true
                        runAutoMatchAndAttribution(activeSettings, allowAutoManualPrompt = false)
                    }
                }
            }
        }
    }

    private fun applySettings(settings: AnimePluginSettings) {
        activeSettings = settings
        // 重建 activeConfig 时强制保留本集会话时间偏移，防止调节透明度/字号冲掉单集偏移
        activeConfig = settings.toDanmakuConfig(isTv = session.isTvDevice).copy(timeOffsetSec = sessionTimeOffsetSec)
        mutableHasPortraitCompanion.value = !session.isTvDevice && settings.recognizeAnime
        mutableHasSideDrawer.value = settings.recognizeAnime
        if (!userToggledPortraitCollapse) {
            mutablePortraitCompanionCollapsed.value = !settings.portraitCommentsDefaultExpanded
        }

        val nextEndpoints = settings.bangumiDataSource.endpoints()
        val nextProxy = settings.normalizedNetworkProxyUrl()
        val nextBangumiInsecure = settings.bangumiDataSource.insecureOriginUrls()
        val nextDandanInsecure = settings.dandanplayInsecureOriginUrls()
        val retiredOrigins = (activeBangumiInsecureOrigins - nextBangumiInsecure) +
            (activeDandanInsecureOrigins - nextDandanInsecure)
        retiredOrigins.forEach { httpClientProvider.evictOriginByUrl(it) }
        activeDandanInsecureOrigins = nextDandanInsecure
        BangumiImagePools.configureProxyUrl(nextProxy)
        BangumiImagePools.configureCustomTlsOrigins(nextBangumiInsecure)
        if (nextEndpoints.identity != endpoints.identity ||
            nextProxy != activeProxyUrl ||
            nextBangumiInsecure != activeBangumiInsecureOrigins
        ) {
            endpoints = nextEndpoints
            activeProxyUrl = nextProxy
            activeBangumiInsecureOrigins = nextBangumiInsecure
            commentProvider = buildCommentProvider(nextEndpoints, settings.recognizeAnime, nextProxy, nextBangumiInsecure)
            catalogApi = buildCatalogApi(nextEndpoints, nextProxy, nextBangumiInsecure)
            commentUiState.deactivate()
            commentUiState = BangumiCommentUiState(commentProvider, scope)
            if (commentConfigured) {
                val ep = attributionResult?.episodeSort?.toLong()
                    ?: currentSignals.episodeHint?.toLong()
                    ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.toLong()
                configureCommentPanel(attributionResult?.subjectId, ep, attributionResult?.episodeId)
            }
        }
        if (!settings.recognizeAnime) {
            commentUiState.deactivate()
        } else {
            syncCommentVisibility()
        }
        syncControlActions()
    }

    private suspend fun computeLazyHash(): Pair<Long, String>? {
        val result = session.media.computePrefixMd5AndSize(PREFIX_HASH_MAX_BYTES) ?: return null
        return if (result.sizeBytes > 0L && result.prefixMd5Hex.isNotBlank()) {
            result.sizeBytes to result.prefixMd5Hex
        } else {
            null
        }
    }

    private suspend fun resolveMatchCacheKey(hashValue: String? = null): String? {
        val resolvedHash = if (session.media.stableRemoteKey == null) hashValue ?: computeLazyHash()?.second else hashValue
        return danmakuManualCacheKey(
            isMediaServer = false,
            recordKey = session.media.mediaKey,
            stableRemoteKey = session.media.stableRemoteKey,
            fileHash = resolvedHash,
        )
    }

    private fun applyOfficialShift(shiftSec: Double) {
        officialShiftSec = shiftSec.coerceIn(-60.0, 60.0)
        sessionTimeOffsetSec = officialShiftSec
        activeConfig = activeConfig.copy(timeOffsetSec = sessionTimeOffsetSec)
    }

    private suspend fun runAutoMatchAndAttribution(
        settings: AnimePluginSettings,
        allowAutoManualPrompt: Boolean,
    ) {
        val startDmEpoch = danmakuEpoch
        val signals = currentSignals
        val api = buildDandanApi(settings)
        val metadataBag = session.media.metadataBag
        val bagTmdbId = metadataBag.tmdbId?.takeIf { it > 0L }
        val bagBangumiSubjectId = metadataBag.bangumiSubjectId?.takeIf { it > 0L }
        val seasonHint = metadataBag.seriesTitle?.let(DanmakuMatcher::extractExplicitSeason)
            ?: signals.seasonHint
            ?: DanmakuMatcher.extractExplicitSeason(cleanedFileName)
            ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
        val episodeHint = if (signals.isSpecial || signals.episodeDecimalHint != null) {
            null
        } else {
            metadataBag.episodeNumber?.takeIf { it > 0 }
                ?: signals.episodeHint
                ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
        }
        val episodeOffsetHint = metadataBag.episodeOffset?.toLong() ?: 0L

        var dandanAnimeTitle: String? = null
        var dandanAnimeId: Long? = null
        var dandanBangumiUrl: String? = null
        var danmakuMatched = false
        var terminalErrorStatus: DanmakuMatchStatus? = null
        danmakuMatchStatus = DanmakuMatchStatus.Matching

        // 0. 直连旁挂本地/WebDAV/SMB 同主干 .danmaku.xml / .xml（零远端列目录，优先于 16 MiB 哈希）
        val sidecarParsed = withContext(Dispatchers.IO) {
            runSuspendCatching {
                val bytes = session.media.loadSiblingSidecar(SIDECAR_XML_SUFFIXES, MAX_SIDECAR_XML_BYTES)
                if (bytes != null && bytes.isNotEmpty()) {
                    BiliXmlSource.parse(bytes.decodeToString())
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())
        }
        if (sidecarParsed.isNotEmpty()) {
            if (danmakuEpoch != startDmEpoch) return
            entries = sidecarParsed
            currentDanmakuMatchMethod = DanmakuMatchMethod.BILI_XML
            danmakuMatchStatus = DanmakuMatchStatus.Matched(
                method = DanmakuMatchMethod.BILI_XML,
                animeTitle = cleanedFileName,
                episodeTitle = "",
                count = sidecarParsed.size,
            )
            danmakuMatched = true
            if (settings.danmakuShowMatchToast) {
                session.showToast("已自动加载旁挂 XML 弹幕（${sidecarParsed.size} 条）")
            }
        }

        if (!danmakuMatched && api != null) {
            withContext(Dispatchers.IO) {
                var cachedHash: Pair<Long, String>? = null
                suspend fun lazyHash(): Pair<Long, String>? {
                    if (cachedHash == null) cachedHash = computeLazyHash()
                    return cachedHash
                }

                val directCacheKey = danmakuManualCacheKey(
                    isMediaServer = false,
                    recordKey = session.media.mediaKey,
                    stableRemoteKey = session.media.stableRemoteKey,
                    fileHash = null,
                )
                val cachedEntry = directCacheKey?.let { manualMatchRepo.load(it) }
                    ?: if (session.media.stableRemoteKey == null) {
                        lazyHash()?.second?.let { h -> manualMatchRepo.load(h) }
                    } else null

                if (cachedEntry != null &&
                    cachedEntry.episodeId > 0L &&
                    shouldPreferManualMatchCacheEntry(cachedEntry, metadataBag)
                ) {
                    val fetchRes = runSuspendCatching { DandanplaySourceProvider(api).fetch(cachedEntry.episodeId) }
                    val fetched = fetchRes.getOrDefault(emptyList())
                    if (fetched.isNotEmpty()) {
                        val method = runCatching { DanmakuMatchMethod.valueOf(cachedEntry.matchMethod.orEmpty()) }
                            .getOrDefault(DanmakuMatchMethod.DANDANPLAY_DATABASE)
                        withContext(Dispatchers.Main) {
                            if (danmakuEpoch == startDmEpoch) {
                                entries = fetched
                                currentDanmakuMatchMethod = method
                                danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                    method = method,
                                    animeTitle = cachedEntry.animeTitle,
                                    episodeTitle = cachedEntry.episodeTitle,
                                    count = fetched.size,
                                )
                                if (settings.danmakuShowMatchToast) {
                                    session.showToast("弹幕已加载（缓存：${cachedEntry.animeTitle}）")
                                }
                            }
                        }
                        dandanAnimeTitle = cachedEntry.animeTitle
                        dandanAnimeId = cachedEntry.animeId
                        danmakuMatched = true
                    } else if (fetchRes.isFailure) {
                        terminalErrorStatus = classifyDandanError(fetchRes.exceptionOrNull())
                    }
                }

                // 1.5 同目录弹幕绑定传播（FolderDanmakuBinding）：手动绑定或高置信自动绑定免重复匹配
                if (!danmakuMatched && !metadataBag.hasStructuredIdentifiers && !folderCacheKey.isNullOrBlank()) {
                    val folderBinding = manualMatchRepo.loadFolder(folderCacheKey)
                    if (folderBinding != null && shouldUseFolderDanmakuBinding(folderBinding, signals)) {
                        val bgmRes = runSuspendCatching { api.bangumi(folderBinding.animeId).bangumi }
                        val bgm = bgmRes.getOrNull()
                        if (bgm != null) {
                            val located = DanmakuMatcher(api).locateEpisode(
                                episodes = bgm.episodes,
                                fileName = cleanedFileName,
                                episodeHint = episodeHint,
                                bangumiEpisodeOffset = folderBinding.episodeOffset.toLong(),
                                allowFileNameFallback = folderBinding.episodeOffset == 0,
                                siblingMinEpisode = signals.siblingMinEpisode,
                                isSpecial = signals.isSpecial,
                                specialIndex = signals.specialIndex,
                                episodeDecimalHint = signals.episodeDecimalHint,
                                strictOffset = folderBinding.episodeOffset != 0,
                            )
                            if (located != null) {
                                val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(located.episodeId) }
                                    .getOrDefault(emptyList())
                                if (fetched.isNotEmpty()) {
                                    val method = if (folderBinding.manual) DanmakuMatchMethod.MANUAL else DanmakuMatchMethod.DANDANPLAY_DATABASE
                                    withContext(Dispatchers.Main) {
                                        if (danmakuEpoch == startDmEpoch) {
                                            entries = fetched
                                            currentDanmakuMatchMethod = method
                                            danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                                method = method,
                                                animeTitle = bgm.animeTitle,
                                                episodeTitle = located.episodeTitle,
                                                count = fetched.size,
                                            )
                                            if (settings.danmakuShowMatchToast) {
                                                session.showToast("弹幕匹配：目录绑定（${bgm.animeTitle}）")
                                            }
                                        }
                                    }
                                    dandanAnimeTitle = bgm.animeTitle
                                    dandanAnimeId = bgm.animeId
                                    dandanBangumiUrl = bgm.bangumiUrl
                                    danmakuMatched = true
                                    val saveKey = directCacheKey ?: cachedHash?.second
                                    if (saveKey != null) {
                                        manualMatchRepo.save(
                                            saveKey,
                                            ManualMatchCacheEntry(
                                                episodeId = located.episodeId,
                                                animeId = bgm.animeId,
                                                animeTitle = bgm.animeTitle,
                                                episodeTitle = located.episodeTitle,
                                                updatedAt = System.currentTimeMillis(),
                                                matchMethod = DanmakuMatchMethod.DANDANPLAY_DATABASE.name,
                                            ),
                                        )
                                        mediaKeyIndex.link(session.media.mediaKey, matchCacheKey = saveKey, folderCacheKey = folderCacheKey)
                                    }
                                }
                            }
                        } else if (bgmRes.isFailure) {
                            terminalErrorStatus = classifyDandanError(bgmRes.exceptionOrNull())
                        }
                    }
                }

                if (!danmakuMatched && terminalErrorStatus == null) {
                    val matcher = DanmakuMatcher(api)
                    val matchAttempt = runSuspendCatching {
                        matcher.match(
                            fileName = cleanedFileName,
                            urlOrPath = session.media.urlOrPath,
                            config = DanmakuMatchConfig(
                                tmdbIdMatchPattern = settings.tmdbIdMatchPattern,
                                matchOrder = settings.matchOrder(),
                            ),
                            hashProvider = { lazyHash() },
                            databaseTmdbId = bagTmdbId,
                            seasonHint = seasonHint,
                            episodeHint = episodeHint,
                            episodeOrdinalHint = metadataBag.episodeNumber?.takeIf { it > 0 },
                            bangumiEpisodeOffset = episodeOffsetHint,
                            databaseBangumiSubjectId = bagBangumiSubjectId,
                            seriesTitleHint = metadataBag.seriesTitle,
                            signals = signals,
                        )
                    }
                    if (matchAttempt.isFailure) {
                        terminalErrorStatus = classifyDandanError(matchAttempt.exceptionOrNull())
                    }
                    val matched = matchAttempt.getOrNull()
                    if (matched != null) {
                        val fetchRes = runSuspendCatching { DandanplaySourceProvider(api).fetch(matched.episodeId) }
                        if (fetchRes.isFailure) {
                            terminalErrorStatus = classifyDandanError(fetchRes.exceptionOrNull())
                        }
                        val fetched = fetchRes.getOrDefault(emptyList())
                        if (fetched.isNotEmpty() || fetchRes.isSuccess) {
                            withContext(Dispatchers.Main) {
                                if (danmakuEpoch == startDmEpoch) {
                                    entries = fetched
                                    currentDanmakuMatchMethod = matched.matchMethod
                                    if (matched.shift != 0) {
                                        applyOfficialShift(matched.shift.toDouble())
                                    }
                                    danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                        method = matched.matchMethod,
                                        animeTitle = matched.animeTitle,
                                        episodeTitle = matched.episodeTitle,
                                        count = fetched.size,
                                    )
                                    if (settings.danmakuShowMatchToast) {
                                        session.showToast("弹幕匹配：${matchMethodLabel(matched.matchMethod)}（${matched.animeTitle}）")
                                    }
                                }
                            }
                            dandanAnimeTitle = matched.animeTitle
                            dandanAnimeId = matched.animeId
                            danmakuMatched = true
                            val saveKey = danmakuManualCacheKey(
                                isMediaServer = false,
                                recordKey = session.media.mediaKey,
                                stableRemoteKey = session.media.stableRemoteKey,
                                fileHash = cachedHash?.second,
                            )
                            val autoTtl = if (matched.ambiguous) {
                                ManualMatchCacheRepository.SHORT_AUTO_TTL_MS
                            } else {
                                ManualMatchCacheRepository.DEFAULT_AUTO_TTL_MS
                            }
                            if (saveKey != null && !matched.ambiguous) {
                                manualMatchRepo.save(
                                    saveKey,
                                    ManualMatchCacheEntry(
                                        episodeId = matched.episodeId,
                                        animeId = matched.animeId,
                                        animeTitle = matched.animeTitle,
                                        episodeTitle = matched.episodeTitle,
                                        updatedAt = System.currentTimeMillis(),
                                        matchMethod = matched.matchMethod.name,
                                    ),
                                    ttlMillis = autoTtl,
                                )
                                mediaKeyIndex.link(session.media.mediaKey, matchCacheKey = saveKey, folderCacheKey = folderCacheKey)
                            }
                            // 仅在高置信（非歧义、非文件名模糊搜索）时写入自动目录弹幕绑定
                            if (!matched.ambiguous &&
                                matched.matchMethod in setOf(
                                    DanmakuMatchMethod.HASH,
                                    DanmakuMatchMethod.BANGUMI_DATABASE,
                                    DanmakuMatchMethod.TMDB_DATABASE,
                                    DanmakuMatchMethod.TMDB_PATH,
                                    DanmakuMatchMethod.TMDB_QUICK,
                                ) &&
                                canWriteFolderDanmakuBinding(folderCacheKey, signals, episodeHint, episodeHint)
                            ) {
                                manualMatchRepo.saveFolder(
                                    folderCacheKey = folderCacheKey!!,
                                    binding = FolderDanmakuBinding(
                                        animeId = matched.animeId,
                                        animeTitle = matched.animeTitle,
                                        episodeOffset = 0,
                                        mediaForm = signals.mediaFormHint.name,
                                        sampleFileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot,
                                        updatedAtMs = System.currentTimeMillis(),
                                        manual = false,
                                    ),
                                    ttlMillis = autoTtl,
                                )
                            }
                        }
                    } else if (cachedEntry != null && cachedEntry.episodeId > 0L) {
                        val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(cachedEntry.episodeId) }
                            .getOrDefault(emptyList())
                        if (fetched.isNotEmpty()) {
                            val method = runCatching { DanmakuMatchMethod.valueOf(cachedEntry.matchMethod.orEmpty()) }
                                .getOrDefault(DanmakuMatchMethod.DANDANPLAY_DATABASE)
                            withContext(Dispatchers.Main) {
                                if (danmakuEpoch == startDmEpoch) {
                                    entries = fetched
                                    currentDanmakuMatchMethod = method
                                    danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                        method = method,
                                        animeTitle = cachedEntry.animeTitle,
                                        episodeTitle = cachedEntry.episodeTitle,
                                        count = fetched.size,
                                    )
                                }
                            }
                            dandanAnimeTitle = cachedEntry.animeTitle
                            dandanAnimeId = cachedEntry.animeId
                            danmakuMatched = true
                        }
                    }
                }
            }
        }

        if (danmakuEpoch != startDmEpoch) return
        currentDandanAnimeTitle = dandanAnimeTitle
        currentDandanAnimeId = dandanAnimeId
        currentDandanBangumiUrl = dandanBangumiUrl

        // 仅在评论面板立即可见（手机竖屏默认展开或抽屉已开）或弹幕未命中需反向补救时立即归因；其余场景在展开评论时惰性触发
        val needAttributionNow = isCommentUiVisible || isPortraitDefaultExpandedPhone || (!danmakuMatched && terminalErrorStatus == null)
        if (needAttributionNow) {
            val attribution = ensureBangumiAttribution(
                settings = settings,
                api = api,
                dandanAnimeTitle = dandanAnimeTitle,
                dandanAnimeId = dandanAnimeId,
                dandanBangumiUrl = dandanBangumiUrl,
                seasonHint = seasonHint,
                episodeHint = episodeHint,
            )

            // Bangumi -> Dandanplay 反向补救：优先按 subjectId 精确桥接，再降级官名文件名搜索
            val rescuedSubjectId = attribution?.subjectId
            if (api != null && !danmakuMatched && terminalErrorStatus == null &&
                attribution != null && rescuedSubjectId != null && !attribution.conflict &&
                danmakuEpoch == startDmEpoch
            ) {
                val rescued = withContext(Dispatchers.IO) {
                    val matcher = DanmakuMatcher(api)
                    val matchRes = matcher.matchByBangumiSubject(
                        subjectId = rescuedSubjectId,
                        fileName = cleanedFileName,
                        seriesTitleHint = attribution.animeTitle,
                        season = seasonHint,
                        episodeHint = episodeHint,
                        bangumiEpisodeOffset = episodeOffsetHint,
                        isSpecial = signals.isSpecial,
                        specialIndex = signals.specialIndex,
                        episodeDecimalHint = signals.episodeDecimalHint,
                    ) ?: attribution.animeTitle?.takeIf { it.isNotBlank() }?.let { officialTitle ->
                        matcher.matchByFileName(
                            fileName = cleanedFileName,
                            seasonHint = seasonHint,
                            episodeHint = episodeHint,
                            bangumiEpisodeOffset = episodeOffsetHint,
                            seriesTitleHint = officialTitle,
                            signals = signals,
                        )
                    }
                    if (matchRes != null) {
                        val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(matchRes.episodeId) }
                            .getOrDefault(emptyList())
                        matchRes to fetched
                    } else null
                }
                if (rescued != null && rescued.second.isNotEmpty() && danmakuEpoch == startDmEpoch) {
                    entries = rescued.second
                    currentDanmakuMatchMethod = rescued.first.matchMethod
                    currentDandanAnimeTitle = rescued.first.animeTitle
                    currentDandanAnimeId = rescued.first.animeId
                    danmakuMatchStatus = DanmakuMatchStatus.Matched(
                        method = rescued.first.matchMethod,
                        animeTitle = rescued.first.animeTitle,
                        episodeTitle = rescued.first.episodeTitle,
                        count = rescued.second.size,
                    )
                    danmakuMatched = true
                    if (settings.danmakuShowMatchToast) {
                        session.showToast("弹幕反向匹配：${rescued.first.animeTitle}")
                    }
                }
            }
        }

        if (danmakuEpoch != startDmEpoch) return
        if (!danmakuMatched) {
            danmakuMatchStatus = terminalErrorStatus ?: DanmakuMatchStatus.NoMatch
            if (api != null) {
                when (val st = danmakuMatchStatus) {
                    is DanmakuMatchStatus.RateLimited -> {
                        if (settings.danmakuShowMatchToast) {
                            val sec = st.retryAfterSec?.let { "（约 ${it} 秒后重试）" }.orEmpty()
                            session.showToast("弹幕服务触发限流$sec")
                        }
                    }
                    is DanmakuMatchStatus.AuthError -> {
                        if (settings.danmakuShowMatchToast) {
                            session.showToast("弹幕鉴权失败，请检查接口凭证设置")
                        }
                    }
                    is DanmakuMatchStatus.NetworkError -> {
                        if (settings.danmakuShowMatchToast) {
                            session.showToast("弹幕网络异常，可稍后手动匹配")
                        }
                    }
                    else -> {
                        if (settings.danmakuShowMatchToast) {
                            session.showToast("未自动匹配到弹幕")
                        }
                        if (
                            allowAutoManualPrompt &&
                            settings.danmakuAutoManualMatch &&
                            !session.isTvDevice &&
                            !shouldSuppressAutoManualMatch(metadataBag, attributionResult)
                        ) {
                            withContext(Dispatchers.Main) { setManualMatchVisible(true) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureBangumiAttribution(
        settings: AnimePluginSettings = activeSettings,
        api: DandanplayApi? = buildDandanApi(settings),
        dandanAnimeTitle: String? = currentDandanAnimeTitle,
        dandanAnimeId: Long? = currentDandanAnimeId,
        dandanBangumiUrl: String? = currentDandanBangumiUrl,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
    ): StandaloneAttributionResult? {
        if (attributionInFlight) return attributionResult
        attributionInFlight = true
        val startAttrEpoch = attributionEpoch
        try {
            val signals = currentSignals
            val metadataBag = session.media.metadataBag
            val bagBangumiSubjectId = metadataBag.bangumiSubjectId?.takeIf { it > 0L }
            val resolvedSeason = seasonHint
                ?: metadataBag.seriesTitle?.let(DanmakuMatcher::extractExplicitSeason)
                ?: signals.seasonHint
                ?: DanmakuMatcher.extractExplicitSeason(cleanedFileName)
                ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
            val resolvedEp = if (signals.isSpecial || signals.episodeDecimalHint != null) {
                null
            } else {
                episodeHint
                    ?: metadataBag.episodeNumber?.takeIf { it > 0 }
                    ?: signals.episodeHint
                    ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
            }

            // 若已有 dandanAnimeId 但尚未拿到 bangumiUrl，利用进程内 10 分钟缓存补齐（放在弹幕推屏之后不阻塞弹幕显示）
            var resolvedBangumiUrl = dandanBangumiUrl
            if (resolvedBangumiUrl.isNullOrBlank() && dandanAnimeId != null && dandanAnimeId > 0L && api != null) {
                resolvedBangumiUrl = withContext(Dispatchers.IO) {
                    runSuspendCatching { api.bangumi(dandanAnimeId).bangumi?.bangumiUrl }.getOrNull()
                }
                if (!resolvedBangumiUrl.isNullOrBlank()) {
                    currentDandanBangumiUrl = resolvedBangumiUrl
                }
            }

            val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
            mediaKeyIndex.link(session.media.mediaKey, attributionCacheKey = attrKey, folderCacheKey = folderCacheKey)
            val resolver = StandaloneBangumiAttributionResolver(
                catalog = catalogApi,
                commentProvider = commentProvider,
                dandanplayApi = api,
                cacheRepository = attributionCacheRepo,
            )
            val attribution = withContext(Dispatchers.IO) {
                runSuspendCatching {
                    resolver.resolve(
                        StandaloneAttributionRequest(
                            cacheKey = attrKey,
                            fileName = cleanedFileName,
                            dandanAnimeTitle = dandanAnimeTitle ?: metadataBag.seriesTitle,
                            dandanAnimeId = dandanAnimeId,
                            dandanBangumiUrl = resolvedBangumiUrl,
                            episodeHint = resolvedEp,
                            seasonHint = resolvedSeason,
                            externalSubjectId = bagBangumiSubjectId,
                            signals = signals,
                            folderCacheKey = folderCacheKey,
                        ),
                    )
                }.getOrNull()
            }
            if (attributionEpoch != startAttrEpoch) return attributionResult
            attributionResult = attribution
            syncControlActions()
            val episodeNum = attribution?.episodeSort?.toLong()
                ?: resolvedEp?.toLong()
            configureCommentPanel(attribution?.subjectId, episodeNum, attribution?.episodeId)
            return attribution
        } finally {
            attributionInFlight = false
        }
    }

    private fun classifyDandanError(t: Throwable?): DanmakuMatchStatus? {
        if (t == null) return null
        return when (t) {
            is DandanplayHttpException -> when (t.statusCode) {
                429 -> DanmakuMatchStatus.RateLimited(t.retryAfterSeconds)
                401, 403 -> DanmakuMatchStatus.AuthError("HTTP ${t.statusCode}")
                else -> DanmakuMatchStatus.NetworkError("HTTP ${t.statusCode}")
            }
            else -> DanmakuMatchStatus.NetworkError(t.message ?: "网络连接失败")
        }
    }

    private fun syncCommentVisibility() {
        if (isCommentUiVisible && activeSettings.recognizeAnime && attributionResult == null && !attributionInFlight && initialPipelineStarted) {
            scope.launch { ensureBangumiAttribution() }
            return
        }
        if (!commentConfigured) return
        configureCommentPanel(
            subjectId = lastCommentSubjectId,
            episodeNumber = lastCommentEpisodeNumber,
            remoteEpisodeId = lastCommentRemoteEpisodeId,
        )
    }

    /** 面板内选集纠偏后同步当前会话与单集归因缓存，并递增 epoch 防止在途自动归因覆写，避免屏幕旋转或 `applySettings()` 重建丢失。 */
    private fun persistManualCommentEpisodeSelection(ref: BangumiEpisodeRef) {
        attributionEpoch++
        manualAttrEpoch++
        val sortNum = ref.sort.toLong().coerceAtLeast(1L)
        lastCommentRemoteEpisodeId = ref.id
        lastCommentEpisodeNumber = sortNum
        val currentAttr = attributionResult
        val subjectId = currentAttr?.subjectId ?: lastCommentSubjectId
        if (currentAttr != null) {
            attributionResult = currentAttr.copy(
                episodeId = ref.id,
                episodeSort = ref.sort,
                episodeTitle = ref.title.takeIf { it.isNotBlank() },
                conflict = false,
            )
            syncControlActions()
        }
        if (subjectId != null && subjectId > 0L) {
            val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
            val title = currentAttr?.animeTitle.orEmpty()
            scope.launch(Dispatchers.IO) {
                attributionCacheRepo.save(
                    cacheKey = attrKey,
                    subjectId = subjectId,
                    animeTitle = title,
                    manual = true,
                    episodeId = ref.id,
                    episodeSort = ref.sort,
                    episodeTitle = ref.title.takeIf { it.isNotBlank() },
                )
                mediaKeyIndex.link(
                    session.media.mediaKey,
                    attributionCacheKey = attrKey,
                    folderCacheKey = folderCacheKey,
                )
            }
        }
    }

    private fun configureCommentPanel(
        subjectId: Long?,
        episodeNumber: Long?,
        remoteEpisodeId: Long? = null,
    ) {
        lastCommentSubjectId = subjectId
        lastCommentEpisodeNumber = episodeNumber
        lastCommentRemoteEpisodeId = remoteEpisodeId
        val resolvedEpisode = episodeNumber?.takeIf { it > 0L } ?: 1L
        val localEpisode = LocalCommentEpisode(
            id = resolvedEpisode,
            number = resolvedEpisode,
            title = null,
            remoteEpisodeId = remoteEpisodeId?.takeIf { it > 0L },
        )
        commentUiState.configure(
            key = resolvedEpisode,
            subject = subjectId,
            episodes = listOf(localEpisode),
            active = activeSettings.recognizeAnime && subjectId != null && isCommentUiVisible,
            preferredEpisodeId = localEpisode.id,
        )
        commentConfigured = true
    }

    @Composable
    override fun VideoOverlayContent(modifier: Modifier) {
        val overlayBrightness by session.overlayBrightness.collectAsStateWithLifecycle()
        DanmakuLayer(
            positionFlow = session.positionMs,
            playbackStateFlow = session.playbackState,
            seekEvents = session.seekEvents,
            entries = entries,
            config = activeConfig,
            isTv = session.isTvDevice,
            overlayBrightness = overlayBrightness,
            modifier = modifier,
        )
    }

    @Composable
    override fun PortraitCompanionContent(modifier: Modifier) {
        DisposableEffect(Unit) {
            portraitSurfaceMounted = true
            syncCommentVisibility()
            onDispose {
                portraitSurfaceMounted = false
                syncCommentVisibility()
            }
        }
        val collapsed by isPortraitCompanionCollapsed.collectAsStateWithLifecycle()
        val listState = rememberLazyListState()
        val summary = buildAttributionSummary(attributionResult)
        val commentUsedOfficialFallback by commentProvider.usedOfficialFallbackFlow.collectAsStateWithLifecycle()
        val gatewayFallbackActive = endpoints.preset == BangumiSourcePreset.GATEWAY &&
            (BangumiGatewayRequestGate.isGatewayCircuitOpen() || commentUsedOfficialFallback)
        val effectiveEmojiBase = if (gatewayFallbackActive) OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl else endpoints.imageBaseUrl
        val effectiveAllowedHosts = if (gatewayFallbackActive) {
            endpoints.allowedAvatarHosts + OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts
        } else {
            endpoints.allowedAvatarHosts
        }
        BangumiEpisodeCommentPanel(
            state = commentUiState,
            configured = commentConfigured,
            listState = listState,
            expanded = !collapsed,
            onExpandedChange = { nextExpanded ->
                userToggledPortraitCollapse = true
                mutablePortraitCompanionCollapsed.value = !nextExpanded
                syncCommentVisibility()
            },
            modifier = modifier,
            emojiBaseUrl = effectiveEmojiBase,
            allowedImageHosts = effectiveAllowedHosts,
            allowCustomImageTls = activeBangumiInsecureOrigins.isNotEmpty(),
            attributionSummary = summary,
            isDrawer = false,
            isTv = false,
            collapsible = true,
            onChangeBangumiSubject = { setBangumiSubjectVisible(true) },
            onSelectRemoteEpisode = ::persistManualCommentEpisodeSelection,
        )
    }

    @Composable
    override fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    ) {
        DisposableEffect(Unit) {
            sideDrawerMounted = true
            syncCommentVisibility()
            onDispose {
                sideDrawerMounted = false
                syncCommentVisibility()
            }
        }
        val wrappedClose = {
            sideDrawerMounted = false
            syncCommentVisibility()
            onClose()
        }
        val listState = rememberLazyListState()
        val summary = buildAttributionSummary(attributionResult)
        val commentUsedOfficialFallback by commentProvider.usedOfficialFallbackFlow.collectAsStateWithLifecycle()
        val gatewayFallbackActive = endpoints.preset == BangumiSourcePreset.GATEWAY &&
            (BangumiGatewayRequestGate.isGatewayCircuitOpen() || commentUsedOfficialFallback)
        val effectiveEmojiBase = if (gatewayFallbackActive) OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl else endpoints.imageBaseUrl
        val effectiveAllowedHosts = if (gatewayFallbackActive) {
            endpoints.allowedAvatarHosts + OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts
        } else {
            endpoints.allowedAvatarHosts
        }
        BangumiEpisodeCommentPanel(
            state = commentUiState,
            configured = commentConfigured,
            listState = listState,
            expanded = true,
            onExpandedChange = {},
            modifier = modifier,
            emojiBaseUrl = effectiveEmojiBase,
            allowedImageHosts = effectiveAllowedHosts,
            allowCustomImageTls = activeBangumiInsecureOrigins.isNotEmpty(),
            attributionSummary = summary,
            isDrawer = true,
            isTv = isTv,
            onChangeBangumiSubject = { setBangumiSubjectVisible(true) },
            onSelectRemoteEpisode = ::persistManualCommentEpisodeSelection,
            onCloseDrawer = wrappedClose,
        )
    }

    @Composable
    override fun OverlayDialogsContent() {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useQuickRightDrawer = session.isTvDevice || isLandscape
        val renderQuickSettings: @Composable (Modifier) -> Unit = { panelModifier ->
            DanmakuQuickSettingsDialog(
                config = activeConfig,
                matchStatus = danmakuMatchStatus,
                officialShiftSec = officialShiftSec.roundToInt(),
                apiReady = dandanApi != null,
                recognizeAnime = activeSettings.recognizeAnime,
                loadedCount = entries.size,
                attributionLabel = attributionResult?.animeTitle,
                isTv = session.isTvDevice,
                modifier = panelModifier,
                onConfigChange = { next ->
                    val clampedOffset = next.timeOffsetSec.coerceIn(-60.0, 60.0)
                    sessionTimeOffsetSec = clampedOffset
                    val normalizedNext = next.copy(timeOffsetSec = clampedOffset)
                    activeConfig = normalizedNext
                    syncControlActions()
                    scope.launch {
                        settingsStore.update { it.withDanmakuConfig(normalizedNext, isTv = session.isTvDevice) }
                    }
                },
                onOpenManualMatch = {
                    setQuickSettingsVisible(false)
                    setManualMatchVisible(true)
                },
                onImportLocalXml = {
                    setQuickSettingsVisible(false)
                    session.pickLocalExternalFile(arrayOf("*/*")) { path ->
                        val xmlEpoch = ++danmakuEpoch
                        manualDanmakuEpoch++
                        scope.launch {
                            val parsed = withContext(Dispatchers.IO) {
                                runCatching { BiliXmlSource.parse(File(path).readText()) }.getOrDefault(emptyList())
                            }
                            if (danmakuEpoch != xmlEpoch) return@launch
                            if (parsed.isNotEmpty()) {
                                entries = parsed
                                currentDanmakuMatchMethod = DanmakuMatchMethod.BILI_XML
                                danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                    method = DanmakuMatchMethod.BILI_XML,
                                    animeTitle = File(path).name,
                                    episodeTitle = "",
                                    count = parsed.size,
                                )
                                session.showToast("已载入本地 XML 弹幕 (${parsed.size} 条)")
                            } else {
                                session.showToast("XML 文件中未解析到有效弹幕")
                            }
                        }
                    }
                },
                onChangeBangumiSubject = {
                    setQuickSettingsVisible(false)
                    setBangumiSubjectVisible(true)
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

        val api = dandanApi
        if (showManualMatchDialog && api != null) {
            val initialKeyword = currentSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: DanmakuMatcher.cleanSearchKeyword(cleanedFileName)
            ManualMatchDialog(
                api = api,
                initialKeyword = initialKeyword,
                queryCandidates = currentSignals.queryCandidates,
                episodeHint = session.media.metadataBag.episodeNumber ?: currentSignals.episodeHint,
                isTv = session.isTvDevice,
                onConfirm = { sel ->
                    setManualMatchVisible(false)
                    val dmEpoch = ++danmakuEpoch
                    manualDanmakuEpoch++
                    scope.launch {
                        val fetched = withContext(Dispatchers.IO) {
                            runSuspendCatching { DandanplaySourceProvider(api).fetch(sel.episodeId) }
                                .getOrDefault(emptyList())
                        }
                        if (danmakuEpoch != dmEpoch) return@launch
                        entries = fetched
                        currentDanmakuMatchMethod = DanmakuMatchMethod.MANUAL
                        currentDandanAnimeId = sel.animeId
                        currentDandanAnimeTitle = sel.animeTitle
                        danmakuMatchStatus = DanmakuMatchStatus.Matched(
                            method = DanmakuMatchMethod.MANUAL,
                            animeTitle = sel.animeTitle,
                            episodeTitle = sel.episodeTitle,
                            count = fetched.size,
                        )
                        val signals = currentSignals
                        val pickedNumericEp = sel.episodeNumber?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                        val localNumericEp = session.media.metadataBag.episodeNumber?.takeIf { it > 0 }
                            ?: signals.episodeHint?.takeIf { it > 0 }
                            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }

                        val bgmUrl = withContext(Dispatchers.IO) {
                            val cacheKey = resolveMatchCacheKey()
                            if (cacheKey != null) {
                                manualMatchRepo.save(
                                    cacheKey,
                                    ManualMatchCacheEntry(
                                        episodeId = sel.episodeId,
                                        animeId = sel.animeId,
                                        animeTitle = sel.animeTitle,
                                        episodeTitle = sel.episodeTitle,
                                        updatedAt = System.currentTimeMillis(),
                                        matchMethod = DanmakuMatchMethod.MANUAL.name,
                                    ),
                                )
                                mediaKeyIndex.link(
                                    session.media.mediaKey,
                                    matchCacheKey = cacheKey,
                                    folderCacheKey = folderCacheKey,
                                )
                            }
                            // 写入受护栏保护的目录级手动弹幕绑定（防异构/泛用/剧场版/SP 投毒）
                            if (canWriteFolderDanmakuBinding(folderCacheKey, signals, pickedNumericEp, localNumericEp)) {
                                manualMatchRepo.saveFolder(
                                    folderCacheKey = folderCacheKey!!,
                                    binding = FolderDanmakuBinding(
                                        animeId = sel.animeId,
                                        animeTitle = sel.animeTitle,
                                        episodeOffset = localNumericEp!! - pickedNumericEp!!,
                                        mediaForm = signals.mediaFormHint.name,
                                        sampleFileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot,
                                        updatedAtMs = System.currentTimeMillis(),
                                        manual = true,
                                    ),
                                )
                            }
                            runSuspendCatching { api.bangumi(sel.animeId).bangumi?.bangumiUrl }.getOrNull()
                        }
                        if (!bgmUrl.isNullOrBlank()) {
                            currentDandanBangumiUrl = bgmUrl
                        }
                        session.showToast("弹幕已匹配：${sel.animeTitle}")

                        // 双向联动（Dandanplay -> Bangumi）：仅在当前无 manual==true Bangumi 绑定且类型合规时联动更新
                        val bridgedSubjectId = extractBangumiSubjectIdFromUrl(bgmUrl)
                        if (bridgedSubjectId != null && activeSettings.recognizeAnime) {
                            val linkedAttrEpoch = ++attributionEpoch
                            val linkedAttr = withContext(Dispatchers.IO) {
                                val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
                                val existingEp = attributionCacheRepo.load(attrKey)
                                val existingFolder = folderCacheKey?.let { attributionCacheRepo.loadFolder(it) }
                                if (existingEp?.manual == true || existingFolder?.manual == true) {
                                    return@withContext null
                                }
                                val allowedTypes = signals.categoryHint.primaryBangumiTypes()
                                val subject = runSuspendCatching { catalogApi.getSubject(bridgedSubjectId) }.getOrNull()
                                val typeOk = subject?.type != null && subject.type in allowedTypes
                                if (!typeOk) return@withContext null
                                attributionCacheRepo.clear(attrKey)
                                folderCacheKey?.let { attributionCacheRepo.clearFolderIfAuto(it) }
                                val resolver = StandaloneBangumiAttributionResolver(
                                    catalog = catalogApi,
                                    commentProvider = commentProvider,
                                    dandanplayApi = api,
                                    cacheRepository = attributionCacheRepo,
                                )
                                runSuspendCatching {
                                    resolver.resolve(
                                        StandaloneAttributionRequest(
                                            cacheKey = attrKey,
                                            fileName = cleanedFileName,
                                            dandanAnimeTitle = sel.animeTitle,
                                            dandanAnimeId = sel.animeId,
                                            dandanBangumiUrl = bgmUrl,
                                            episodeHint = pickedNumericEp ?: localNumericEp,
                                            signals = signals,
                                            folderCacheKey = folderCacheKey,
                                        ),
                                    )
                                }.getOrNull()
                            }
                            if (linkedAttr != null && attributionEpoch == linkedAttrEpoch) {
                                attributionResult = linkedAttr
                                syncControlActions()
                                val epNum = linkedAttr.episodeSort?.toLong() ?: pickedNumericEp?.toLong() ?: localNumericEp?.toLong()
                                configureCommentPanel(linkedAttr.subjectId, epNum, linkedAttr.episodeId)
                            }
                        }
                    }
                },
                onDismiss = { setManualMatchVisible(false) },
            )
        }

        if (showBangumiSubjectDialog) {
            val initialKeyword = attributionResult?.animeTitle
                ?.takeIf { it.isNotBlank() }
                ?: currentSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: DanmakuMatcher.cleanSearchKeyword(cleanedFileName)
            ManualBangumiSubjectDialog(
                catalog = catalogApi,
                initialKeyword = initialKeyword,
                initialCandidates = attributionResult?.candidates.orEmpty(),
                queryCandidates = currentSignals.queryCandidates,
                isTv = session.isTvDevice,
                onConfirm = { candidate: BangumiCandidate ->
                    setBangumiSubjectVisible(false)
                    val manualEpoch = ++attributionEpoch
                    manualAttrEpoch++
                    scope.launch {
                        val signals = currentSignals
                        val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
                        val resolver = StandaloneBangumiAttributionResolver(
                            catalog = catalogApi,
                            commentProvider = commentProvider,
                            dandanplayApi = dandanApi,
                            cacheRepository = attributionCacheRepo,
                        )
                        val manualEpHint = if (signals.isSpecial || signals.episodeDecimalHint != null) {
                            null
                        } else {
                            session.media.metadataBag.episodeNumber?.takeIf { it > 0 }
                                ?: signals.episodeHint
                                ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
                        }
                        val updated = withContext(Dispatchers.IO) {
                            resolver.resolve(
                                StandaloneAttributionRequest(
                                    cacheKey = attrKey,
                                    fileName = cleanedFileName,
                                    episodeHint = manualEpHint,
                                    manualSubjectId = candidate.subjectId,
                                    signals = signals,
                                    folderCacheKey = folderCacheKey,
                                ),
                            )
                        }
                        if (attributionEpoch != manualEpoch) return@launch
                        mediaKeyIndex.link(session.media.mediaKey, attributionCacheKey = attrKey, folderCacheKey = folderCacheKey)
                        attributionResult = updated
                        syncControlActions()
                        val ep = updated.episodeSort?.toLong()
                            ?: signals.episodeHint?.toLong()
                            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.toLong()
                        configureCommentPanel(updated.subjectId, ep, updated.episodeId)
                        session.showToast("Bangumi 已绑定：${candidate.title}")

                        // 双向联动（Bangumi -> Dandanplay）：仅在当前弹幕非 MANUAL/BILI_XML/精确 HASH 时按 subjectId 反救弹幕
                        val currentApi = dandanApi
                        val danmakuLocked = currentDanmakuMatchMethod in setOf(
                            DanmakuMatchMethod.MANUAL,
                            DanmakuMatchMethod.BILI_XML,
                            DanmakuMatchMethod.HASH,
                        )
                        if (currentApi != null && !danmakuLocked) {
                            val dmEpoch = ++danmakuEpoch
                            val linkedDm = withContext(Dispatchers.IO) {
                                val matcher = DanmakuMatcher(currentApi)
                                val matchRes = matcher.matchByBangumiSubject(
                                    subjectId = candidate.subjectId,
                                    fileName = cleanedFileName,
                                    seriesTitleHint = candidate.title,
                                    season = signals.seasonHint,
                                    episodeHint = manualEpHint,
                                    isSpecial = signals.isSpecial,
                                    specialIndex = signals.specialIndex,
                                    episodeDecimalHint = signals.episodeDecimalHint,
                                ) ?: matcher.matchByFileName(
                                    fileName = cleanedFileName,
                                    seasonHint = signals.seasonHint,
                                    episodeHint = manualEpHint,
                                    seriesTitleHint = candidate.title,
                                    signals = signals,
                                )
                                if (matchRes != null) {
                                    val fetched = runSuspendCatching { DandanplaySourceProvider(currentApi).fetch(matchRes.episodeId) }
                                        .getOrDefault(emptyList())
                                    matchRes to fetched
                                } else null
                            }
                            if (linkedDm != null && linkedDm.second.isNotEmpty() && danmakuEpoch == dmEpoch) {
                                entries = linkedDm.second
                                currentDanmakuMatchMethod = linkedDm.first.matchMethod
                                currentDandanAnimeId = linkedDm.first.animeId
                                currentDandanAnimeTitle = linkedDm.first.animeTitle
                                danmakuMatchStatus = DanmakuMatchStatus.Matched(
                                    method = linkedDm.first.matchMethod,
                                    animeTitle = linkedDm.first.animeTitle,
                                    episodeTitle = linkedDm.first.episodeTitle,
                                    count = linkedDm.second.size,
                                )
                                session.showToast("已联动更新弹幕：${linkedDm.first.animeTitle}")
                            }
                        }
                    }
                },
                onDismiss = { setBangumiSubjectVisible(false) },
            )
        }
    }

    private fun toggleDanmakuOverlay() {
        val next = activeConfig.copy(enabled = !activeConfig.enabled)
        activeConfig = next
        syncControlActions()
        scope.launch { settingsStore.update { it.withDanmakuConfig(next, isTv = session.isTvDevice) } }
        session.showToast(if (next.enabled) "弹幕已开启" else "弹幕已关闭")
    }

    override fun onKeyEvent(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CAPTIONS,
        KeyEvent.KEYCODE_D,
        -> {
            toggleDanmakuOverlay()
            true
        }
        else -> false
    }

    override fun release() {
        commentUiState.deactivate()
        scope.cancel()
    }

    private fun selectHttpClient(
        insecureOriginUrls: Set<String>,
        proxyUrl: String? = activeProxyUrl,
    ) = if (insecureOriginUrls.isNotEmpty()) {
        httpClientProvider.createOriginScopedTlsClient(
            insecureOriginUrls = insecureOriginUrls,
            followRedirects = false,
            proxyUrl = proxyUrl,
        )
    } else {
        httpClientProvider.createStrictClient(followRedirects = false, proxyUrl = proxyUrl)
    }

    private fun buildDandanApi(settings: AnimePluginSettings): DandanplayApi? {
        val proxy = settings.normalizedNetworkProxyUrl()
        if (settings.dandanplayUseProxy) {
            return DandanplayApi(
                httpClient = selectHttpClient(insecureOriginUrls = emptySet(), proxyUrl = proxy),
                baseUrl = DandanplayProxyConfig.proxyUrl(),
                proxyApiKey = DandanplayProxyConfig.apiKey(),
            )
        }
        if (settings.dandanplayAppId.isBlank()) return null
        val customBaseUrl = settings.normalizedDandanplayBaseUrl()
        return DandanplayApi(
            appId = settings.dandanplayAppId,
            appSecret = settings.dandanplayAppSecret,
            httpClient = selectHttpClient(
                insecureOriginUrls = settings.dandanplayInsecureOriginUrls(),
                proxyUrl = proxy,
            ),
            baseUrl = customBaseUrl,
        )
    }

    private fun buildCommentProvider(
        ep: BangumiEndpointConfig,
        enabled: Boolean,
        proxyUrl: String,
        insecureOrigins: Set<String>,
    ): BangumiCommentProvider {
        val gwEndpoint = if (ep.preset == BangumiSourcePreset.GATEWAY) {
            BangumiGatewayEndpoint(httpClient = selectHttpClient(insecureOriginUrls = emptySet(), proxyUrl = proxyUrl))
        } else null
        return BangumiCommentProvider(
            api = BangumiCommentApi(
                httpClient = selectHttpClient(insecureOriginUrls = insecureOrigins, proxyUrl = proxyUrl),
                officialBaseUrl = ep.apiBaseUrl,
                nextBaseUrl = ep.nextApiBaseUrl,
                gatewayEndpoint = gwEndpoint,
            ),
            isEnabled = { enabled },
            allowedAvatarHosts = ep.allowedAvatarHosts,
            imageBaseUrl = ep.imageBaseUrl,
        )
    }

    private fun buildCatalogApi(
        ep: BangumiEndpointConfig,
        proxyUrl: String,
        insecureOrigins: Set<String>,
    ): BangumiCatalogApi {
        val gwEndpoint = if (ep.preset == BangumiSourcePreset.GATEWAY) {
            BangumiGatewayEndpoint(httpClient = selectHttpClient(insecureOriginUrls = emptySet(), proxyUrl = proxyUrl))
        } else null
        return BangumiCatalogApi(
            httpClient = selectHttpClient(insecureOriginUrls = insecureOrigins, proxyUrl = proxyUrl),
            baseUrl = ep.apiBaseUrl,
            gatewayEndpoint = gwEndpoint,
        )
    }

    private fun resolveSourceScope(providerId: String?, mediaKey: String): String {
        val prefix = providerId?.trim()?.uppercase().orEmpty()
        if (mediaKey.startsWith("webdav:", ignoreCase = true) || mediaKey.startsWith("smb:", ignoreCase = true)) {
            val parts = mediaKey.split(':')
            if (parts.size >= 2 && parts[1].isNotBlank()) {
                return "${parts[0].uppercase()}:${parts[1]}"
            }
        }
        return prefix.ifBlank { "DEFAULT" }
    }

    private fun buildAttributionSummary(result: StandaloneAttributionResult?): String? {
        if (result == null) return null
        val base = result.animeTitle?.takeIf { it.isNotBlank() } ?: return null
        val epText = result.episodeSort?.let {
            if (it % 1.0 == 0.0) "第${it.toLong()}话" else "第${it}话"
        }
        val conflictSuffix = if (result.conflict) "（候选不唯一，可点击编辑更换）" else ""
        return listOfNotNull(base, epText).joinToString(" · ") + conflictSuffix
    }

    private fun matchMethodLabel(method: DanmakuMatchMethod): String = when (method) {
        DanmakuMatchMethod.BANGUMI_DATABASE -> "Bangumi 关联"
        DanmakuMatchMethod.DANDANPLAY_DATABASE -> "历史弹幕库"
        DanmakuMatchMethod.TMDB_DATABASE -> "TMDB 数据库"
        DanmakuMatchMethod.TMDB_PATH -> "TMDB 路径"
        DanmakuMatchMethod.TMDB_QUICK -> "TMDB 匹配"
        DanmakuMatchMethod.HASH -> "文件哈希"
        DanmakuMatchMethod.FILENAME_SEARCH -> "文件名"
        DanmakuMatchMethod.BILI_XML -> "本地 XML"
        DanmakuMatchMethod.MANUAL -> "手动匹配"
        DanmakuMatchMethod.NONE -> "未记录"
    }

    private companion object {
        val SIDECAR_XML_SUFFIXES = listOf("danmaku.xml", "xml")
        const val MAX_SIDECAR_XML_BYTES = 16L * 1024L * 1024L
    }
}

internal fun resolveMetadataMatchTier(
    hasManualBinding: Boolean,
    metadataBag: PlaybackMetadataBag,
    hasFilePrefixHash: Boolean,
): MediaMetadataPriorityTier = when {
    hasManualBinding -> MediaMetadataPriorityTier.USER_MANUAL_BINDING
    metadataBag.hasStructuredIdentifiers -> MediaMetadataPriorityTier.EXTERNAL_PLUGIN_METADATA
    hasFilePrefixHash -> MediaMetadataPriorityTier.FILE_PREFIX_HASH
    else -> MediaMetadataPriorityTier.FILENAME_PATTERN
}

internal fun shouldPreferManualMatchCacheEntry(
    cachedEntry: ManualMatchCacheEntry,
    metadataBag: PlaybackMetadataBag,
): Boolean = cachedEntry.matchMethod == DanmakuMatchMethod.MANUAL.name || !metadataBag.hasStructuredIdentifiers

internal fun shouldSuppressAutoManualMatch(
    metadataBag: PlaybackMetadataBag,
    attribution: StandaloneAttributionResult?,
): Boolean {
    if (metadataBag.hasStructuredIdentifiers) return true
    val source = attribution?.source ?: return false
    return attribution.subjectId != null && source in setOf(
        BangumiAttributionSource.MANUAL_OVERRIDE,
        BangumiAttributionSource.EXTERNAL_METADATA,
        BangumiAttributionSource.LOCAL_CACHE,
    )
}
