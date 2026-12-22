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
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionRequest
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionResult
import io.github.beingnoability.uvuplayer.bangumi.StandaloneBangumiAttributionResolver
import io.github.beingnoability.uvuplayer.bangumi.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentApi
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProvider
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
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayProxyConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplaySourceProvider
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.danmaku.source.danmakuManualCacheKey
import io.github.beingnoability.uvuplayer.domain.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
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
            val (matchKeys, attrKeys) = index.consumeForRemoval(mediaKey)
            matchKeys.forEach { manualMatchRepo?.clear(it) }
            attrKeys.forEach { attributionCacheRepo?.clear(it) }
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

    private val mutableHasSideDrawer = MutableStateFlow(false)
    override val hasSideDrawer: StateFlow<Boolean> = mutableHasSideDrawer.asStateFlow()

    private val mutableHasActiveModal = MutableStateFlow(false)
    override val hasActiveModal: StateFlow<Boolean> = mutableHasActiveModal.asStateFlow()

    private val mutableControlActions = MutableStateFlow<List<ExtensionControlAction>>(emptyList())
    override val controlActions: StateFlow<List<ExtensionControlAction>> = mutableControlActions.asStateFlow()

    private var activeSettings = settingsStore.state.value
    private var activeConfig by mutableStateOf(activeSettings.toDanmakuConfig())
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
                    label = "弹幕与匹配设置",
                    shortLabel = "弹幕",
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

    private val cleanedFileName: String = session.media.fileName
        .takeIf { it.isNotBlank() }
        ?: decodeUrlComponentPreservingPlus(
            session.media.urlOrPath.substringBefore('#').substringBefore('?').substringAfterLast('/'),
        )

    private val mediaSignals = MediaIdentityParser.parse(
        fileName = cleanedFileName,
        logicalPath = session.media.logicalPath,
        siblingFileNames = session.media.siblingFileNames,
    )

    private val folderCacheKey: String? = buildScopedFolderCacheKey(
        sourceScope = resolveSourceScope(session.media.sourceProviderId, session.media.mediaKey),
        normalizedParentDir = mediaSignals.normalizedParentDir,
    )

    init {
        syncControlActions()
        scope.launch {
            val loaded = settingsStore.ensureLoaded()
            applySettings(loaded)
            if (loaded.recognizeAnime) {
                runAutoMatchAndAttribution(loaded)
            }
        }
        scope.launch {
            settingsStore.state.collect { updated ->
                applySettings(updated)
            }
        }
    }

    private fun applySettings(settings: AnimePluginSettings) {
        activeSettings = settings
        activeConfig = settings.toDanmakuConfig()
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
                    ?: mediaSignals.episodeHint?.toLong()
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

    private suspend fun runAutoMatchAndAttribution(settings: AnimePluginSettings) {
        val startEpoch = attributionEpoch
        val api = buildDandanApi(settings)
        val metadataBag = session.media.metadataBag
        val bagTmdbId = metadataBag.tmdbId?.takeIf { it > 0L }
        val bagBangumiSubjectId = metadataBag.bangumiSubjectId?.takeIf { it > 0L }
        val seasonHint = metadataBag.seriesTitle?.let(DanmakuMatcher::extractExplicitSeason)
            ?: mediaSignals.seasonHint
            ?: DanmakuMatcher.extractExplicitSeason(cleanedFileName)
            ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)
        val episodeHint = metadataBag.episodeNumber?.takeIf { it > 0 }
            ?: mediaSignals.episodeHint
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
        val episodeOffsetHint = metadataBag.episodeOffset?.toLong() ?: 0L

        var dandanAnimeTitle: String? = null
        var dandanAnimeId: Long? = null
        var danmakuMatched = false

        if (api != null) {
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
                    val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(cachedEntry.episodeId) }
                        .getOrDefault(emptyList())
                    if (fetched.isNotEmpty()) {
                        entries = fetched
                        dandanAnimeTitle = cachedEntry.animeTitle
                        dandanAnimeId = cachedEntry.animeId
                        danmakuMatched = true
                        if (settings.danmakuShowMatchToast) {
                            session.showToast("弹幕已加载（缓存：${cachedEntry.animeTitle}）")
                        }
                    }
                }

                if (!danmakuMatched) {
                    val matcher = DanmakuMatcher(api)
                    val matched = matcher.match(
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
                        signals = mediaSignals,
                    )
                    if (matched != null) {
                        val fetched = DandanplaySourceProvider(api).fetch(matched.episodeId)
                        entries = fetched
                        dandanAnimeTitle = matched.animeTitle
                        dandanAnimeId = matched.animeId
                        danmakuMatched = true
                        val saveKey = danmakuManualCacheKey(
                            isMediaServer = false,
                            recordKey = session.media.mediaKey,
                            stableRemoteKey = session.media.stableRemoteKey,
                            fileHash = cachedHash?.second,
                        )
                        if (saveKey != null) {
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
                            )
                            mediaKeyIndex.link(session.media.mediaKey, matchCacheKey = saveKey)
                        }
                        if (settings.danmakuShowMatchToast) {
                            session.showToast("弹幕匹配：${matchMethodLabel(matched.matchMethod)}（${matched.animeTitle}）")
                        }
                    } else if (cachedEntry != null && cachedEntry.episodeId > 0L) {
                        // 结构化元数据未命中时回落至已有自动缓存
                        val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(cachedEntry.episodeId) }
                            .getOrDefault(emptyList())
                        if (fetched.isNotEmpty()) {
                            entries = fetched
                            dandanAnimeTitle = cachedEntry.animeTitle
                            dandanAnimeId = cachedEntry.animeId
                            danmakuMatched = true
                        }
                    }
                }
            }
        }

        val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
        mediaKeyIndex.link(session.media.mediaKey, attributionCacheKey = attrKey)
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
                        episodeHint = episodeHint,
                        seasonHint = seasonHint,
                        externalSubjectId = bagBangumiSubjectId,
                        signals = mediaSignals,
                        folderCacheKey = folderCacheKey,
                    ),
                )
            }.getOrNull()
        }
        if (attributionEpoch != startEpoch) return

        // Bangumi -> Dandanplay 反向补救：弹幕未命中但 Bangumi 高置信度识别出官名时用官名补搜一次
        if (api != null && !danmakuMatched && attribution != null && attribution.subjectId != null &&
            !attribution.conflict && !attribution.animeTitle.isNullOrBlank()
        ) {
            val rescued = withContext(Dispatchers.IO) {
                val matcher = DanmakuMatcher(api)
                val matchRes = matcher.matchByFileName(
                    fileName = cleanedFileName,
                    seasonHint = seasonHint,
                    episodeHint = episodeHint,
                    bangumiEpisodeOffset = episodeOffsetHint,
                    seriesTitleHint = attribution.animeTitle,
                    signals = mediaSignals,
                )
                if (matchRes != null) {
                    val fetched = runSuspendCatching { DandanplaySourceProvider(api).fetch(matchRes.episodeId) }
                        .getOrDefault(emptyList())
                    matchRes to fetched
                } else null
            }
            if (rescued != null && rescued.second.isNotEmpty()) {
                entries = rescued.second
                dandanAnimeTitle = rescued.first.animeTitle
                dandanAnimeId = rescued.first.animeId
                danmakuMatched = true
                if (settings.danmakuShowMatchToast) {
                    session.showToast("弹幕反向匹配：${rescued.first.animeTitle}")
                }
            }
        }

        attributionResult = attribution
        syncControlActions()
        val episodeNum = attribution?.episodeSort?.toLong()
            ?: episodeHint?.toLong()
        configureCommentPanel(attribution?.subjectId, episodeNum, attribution?.episodeId)

        if (api != null && !danmakuMatched) {
            if (settings.danmakuShowMatchToast) {
                session.showToast("未自动匹配到弹幕")
            }
            if (
                settings.danmakuAutoManualMatch &&
                !session.isTvDevice &&
                !shouldSuppressAutoManualMatch(metadataBag, attribution)
            ) {
                withContext(Dispatchers.Main) { setManualMatchVisible(true) }
            }
        }
    }

    private fun syncCommentVisibility() {
        if (!commentConfigured) return
        configureCommentPanel(
            subjectId = lastCommentSubjectId,
            episodeNumber = lastCommentEpisodeNumber,
            remoteEpisodeId = lastCommentRemoteEpisodeId,
        )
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
        DanmakuLayer(
            positionFlow = session.positionMs,
            playbackStateFlow = session.playbackState,
            seekEvents = session.seekEvents,
            entries = entries,
            config = activeConfig,
            isTv = session.isTvDevice,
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
            emojiBaseUrl = endpoints.imageBaseUrl,
            allowedImageHosts = endpoints.allowedAvatarHosts,
            allowCustomImageTls = activeBangumiInsecureOrigins.isNotEmpty(),
            attributionSummary = summary,
            isDrawer = false,
            isTv = false,
            collapsible = true,
            onChangeBangumiSubject = { setBangumiSubjectVisible(true) },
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
        BangumiEpisodeCommentPanel(
            state = commentUiState,
            configured = commentConfigured,
            listState = listState,
            expanded = true,
            onExpandedChange = {},
            modifier = modifier,
            emojiBaseUrl = endpoints.imageBaseUrl,
            allowedImageHosts = endpoints.allowedAvatarHosts,
            allowCustomImageTls = activeBangumiInsecureOrigins.isNotEmpty(),
            attributionSummary = summary,
            isDrawer = true,
            isTv = isTv,
            onChangeBangumiSubject = { setBangumiSubjectVisible(true) },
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
                showMatchToast = activeSettings.danmakuShowMatchToast,
                apiReady = dandanApi != null,
                recognizeAnime = activeSettings.recognizeAnime,
                loadedCount = entries.size,
                attributionLabel = attributionResult?.animeTitle,
                isTv = session.isTvDevice,
                modifier = panelModifier,
                onConfigChange = { next ->
                    activeConfig = next
                    syncControlActions()
                    scope.launch { settingsStore.update { it.withDanmakuConfig(next) } }
                },
                onShowMatchToastChange = { show ->
                    scope.launch { settingsStore.update { it.copy(danmakuShowMatchToast = show) } }
                },
                onOpenManualMatch = {
                    setQuickSettingsVisible(false)
                    setManualMatchVisible(true)
                },
                onImportLocalXml = {
                    setQuickSettingsVisible(false)
                    session.pickLocalExternalFile(arrayOf("text/xml", "application/xml", "application/octet-stream")) { path ->
                        scope.launch {
                            val parsed = withContext(Dispatchers.IO) {
                                runCatching { BiliXmlSource.parse(File(path).readText()) }.getOrDefault(emptyList())
                            }
                            if (parsed.isNotEmpty()) {
                                entries = parsed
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
            val initialKeyword = mediaSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: DanmakuMatcher.cleanSearchKeyword(cleanedFileName)
            ManualMatchDialog(
                api = api,
                initialKeyword = initialKeyword,
                onConfirm = { sel ->
                    setManualMatchVisible(false)
                    scope.launch {
                        val fetched = withContext(Dispatchers.IO) {
                            runSuspendCatching { DandanplaySourceProvider(api).fetch(sel.episodeId) }
                                .getOrDefault(emptyList())
                        }
                        entries = fetched
                        val cacheKey = withContext(Dispatchers.IO) { resolveMatchCacheKey() }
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
                            mediaKeyIndex.link(session.media.mediaKey, matchCacheKey = cacheKey)
                        }
                        session.showToast("弹幕已匹配：${sel.animeTitle}")
                    }
                },
                onDismiss = { setManualMatchVisible(false) },
            )
        }

        if (showBangumiSubjectDialog) {
            val initialKeyword = attributionResult?.animeTitle
                ?.takeIf { it.isNotBlank() }
                ?: mediaSignals.queryCandidates.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: DanmakuMatcher.cleanSearchKeyword(cleanedFileName)
            ManualBangumiSubjectDialog(
                catalog = catalogApi,
                initialKeyword = initialKeyword,
                initialCandidates = attributionResult?.candidates.orEmpty(),
                onConfirm = { candidate: BangumiCandidate ->
                    setBangumiSubjectVisible(false)
                    val manualEpoch = ++attributionEpoch
                    scope.launch {
                        val attrKey = session.media.stableRemoteKey ?: session.media.mediaKey
                        val resolver = StandaloneBangumiAttributionResolver(
                            catalog = catalogApi,
                            commentProvider = commentProvider,
                            dandanplayApi = dandanApi,
                            cacheRepository = attributionCacheRepo,
                        )
                        val manualEpHint = session.media.metadataBag.episodeNumber?.takeIf { it > 0 }
                            ?: mediaSignals.episodeHint
                            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
                        val updated = withContext(Dispatchers.IO) {
                            resolver.resolve(
                                StandaloneAttributionRequest(
                                    cacheKey = attrKey,
                                    fileName = cleanedFileName,
                                    episodeHint = manualEpHint,
                                    manualSubjectId = candidate.subjectId,
                                    signals = mediaSignals,
                                    folderCacheKey = folderCacheKey,
                                ),
                            )
                        }
                        if (attributionEpoch != manualEpoch) return@launch
                        mediaKeyIndex.link(session.media.mediaKey, attributionCacheKey = attrKey)
                        attributionResult = updated
                        syncControlActions()
                        val ep = updated.episodeSort?.toLong()
                            ?: mediaSignals.episodeHint?.toLong()
                            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.toLong()
                        configureCommentPanel(updated.subjectId, ep, updated.episodeId)
                        session.showToast("Bangumi 已绑定：${candidate.title}")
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
        scope.launch { settingsStore.update { it.withDanmakuConfig(next) } }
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
        DanmakuMatchMethod.MANUAL -> "手动匹配"
        DanmakuMatchMethod.NONE -> "未记录"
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
