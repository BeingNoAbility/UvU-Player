package io.github.beingnoability.uvuplayer.plugin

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
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.BangumiCatalogApi
import io.github.beingnoability.uvuplayer.bangumi.BangumiEndpointConfig
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayEndpoint
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentApi
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentBackend
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentImageLoader
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProvider
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionRequest
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageLoader
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.CrossSourceHintKeys
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.posterwall.CommentUiState
import io.github.beingnoability.uvuplayer.ui.posterwall.EpisodeCommentPanel
import io.github.beingnoability.uvuplayer.ui.posterwall.LocalCommentEpisode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 平台无关评论会话子模块：
 * 仅依赖 [CommentSourceBackend] 与 [CommentImageLoader] 契约，
 * 独立管理归属解析、竖屏折叠伴生区、横屏/TV 侧边评论抽屉、手动条目/分集纠偏与显式置空，
 * 零依赖任何弹幕后端 API。
 */
internal class CommentSessionFeature(
    private val session: ExtensionPlayerSession,
    private val identity: EpisodeIdentityCoordinator,
    private val settingsStore: AnimePluginSettingsStore,
    private val attributionCacheRepo: BangumiAttributionCacheRepository,
    private val mediaKeyIndex: AnimePluginMediaKeyIndex,
    private val httpClientProvider: ExtensionHttpClientProvider,
    private val scope: CoroutineScope,
    private val isInitialPipelineStarted: () -> Boolean,
    private val externalHintsProvider: suspend () -> Map<String, String>,
    private val onOpenSubjectPicker: () -> Unit,
    private val onStateChanged: () -> Unit,
    private val backendFactory: ((AnimePluginSettings) -> Pair<CommentSourceBackend, CommentImageLoader>)? = null,
) {
    var attributionResult by mutableStateOf<CommentAttributionResult?>(null)
        private set

    var commentConfigured by mutableStateOf(false)
        private set

    private val mutableHasPortraitCompanion = MutableStateFlow(false)
    val hasPortraitCompanion: StateFlow<Boolean> = mutableHasPortraitCompanion.asStateFlow()

    private val mutablePortraitCompanionCollapsed =
        MutableStateFlow(!settingsStore.state.value.portraitCommentsDefaultExpanded)
    val isPortraitCompanionCollapsed: StateFlow<Boolean> = mutablePortraitCompanionCollapsed.asStateFlow()

    private val mutableHasSideDrawer = MutableStateFlow(false)
    val hasSideDrawer: StateFlow<Boolean> = mutableHasSideDrawer.asStateFlow()

    private var userToggledPortraitCollapse = false
    private var portraitSurfaceMounted = false
    private var sideDrawerMounted = false
    private var lastCommentSubjectId: String? = null
    private var lastCommentEpisodeNumber: Long? = null
    private var lastCommentRemoteEpisodeId: String? = null

    val isCommentUiVisible: Boolean
        get() = (portraitSurfaceMounted && !mutablePortraitCompanionCollapsed.value) || sideDrawerMounted

    val isPortraitDefaultExpandedPhone: Boolean
        get() = !session.isTvDevice &&
            !mutablePortraitCompanionCollapsed.value &&
            session.context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE

    val isManuallyCleared: Boolean
        get() = attributionResult?.isExplicitlyEmpty == true

    private var activeSettings = settingsStore.state.value
    private var endpoints by mutableStateOf(activeSettings.bangumiDataSource.endpoints())
    private var activeProxyUrl by mutableStateOf(activeSettings.normalizedNetworkProxyUrl())
    private var activeBangumiInsecureOrigins by mutableStateOf(activeSettings.bangumiDataSource.insecureOriginUrls())

    private var activePair = createBackendAndLoader(activeSettings)
    var commentBackend: CommentSourceBackend = activePair.first
        private set
    private var imageLoader: CommentImageLoader = activePair.second
    private var commentUiState by mutableStateOf(CommentUiState(commentBackend, scope))

    var attributionEpoch: Long = 0L
        private set
    var manualAttrEpoch: Long = 0L
        private set
    private var attributionInFlight = false

    fun applySettings(settings: AnimePluginSettings) {
        activeSettings = settings
        val enabled = settings.bangumiCommentsFeatureEnabled
        mutableHasPortraitCompanion.value = !session.isTvDevice && enabled
        mutableHasSideDrawer.value = enabled
        if (!userToggledPortraitCollapse) {
            mutablePortraitCompanionCollapsed.value = !settings.portraitCommentsDefaultExpanded
        }

        val nextEndpoints = settings.bangumiDataSource.endpoints()
        val nextProxy = settings.normalizedNetworkProxyUrl()
        val nextBangumiInsecure = settings.bangumiDataSource.insecureOriginUrls()
        val retiredOrigins = activeBangumiInsecureOrigins - nextBangumiInsecure
        retiredOrigins.forEach { httpClientProvider.evictOriginByUrl(it) }
        BangumiImagePools.configureProxyUrl(nextProxy)
        BangumiImagePools.configureCustomTlsOrigins(nextBangumiInsecure)
        if (nextEndpoints.identity != endpoints.identity ||
            nextProxy != activeProxyUrl ||
            nextBangumiInsecure != activeBangumiInsecureOrigins
        ) {
            endpoints = nextEndpoints
            activeProxyUrl = nextProxy
            activeBangumiInsecureOrigins = nextBangumiInsecure
            val recreated = createBackendAndLoader(settings)
            commentBackend = recreated.first
            imageLoader = recreated.second
            commentUiState.deactivate()
            commentUiState = CommentUiState(commentBackend, scope)
            if (commentConfigured && enabled) {
                val ep = attributionResult?.episodeSort?.toLong()
                    ?: identity.resolveEpisodeHint()?.toLong()
                configureCommentPanel(attributionResult?.subjectId, ep, attributionResult?.episodeId)
            }
        }
        if (!enabled) {
            commentUiState.deactivate()
        } else {
            syncVisibility()
        }
    }

    fun restorePortraitCollapsed(collapsed: Boolean) {
        userToggledPortraitCollapse = true
        mutablePortraitCompanionCollapsed.value = collapsed
        syncVisibility()
    }

    fun syncVisibility() {
        if (!activeSettings.bangumiCommentsFeatureEnabled) return
        if (isCommentUiVisible && attributionResult == null && !attributionInFlight && isInitialPipelineStarted()) {
            scope.launch { ensureAttribution() }
            return
        }
        if (!commentConfigured) return
        configureCommentPanel(
            subjectId = lastCommentSubjectId,
            episodeNumber = lastCommentEpisodeNumber,
            remoteEpisodeId = lastCommentRemoteEpisodeId,
        )
    }

    suspend fun ensureAttribution(
        externalHints: Map<String, String>? = null,
        seasonHint: Int? = null,
        episodeHint: Int? = null,
    ): CommentAttributionResult? {
        if (attributionInFlight) return attributionResult
        attributionInFlight = true
        val startAttrEpoch = attributionEpoch
        try {
            val baseHints = externalHints ?: externalHintsProvider()
            val mergedHints = buildMap {
                putAll(baseHints)
                if (CrossSourceHintKeys.SERIES_TITLE !in this) {
                    identity.metadataBag.seriesTitle?.takeIf { it.isNotBlank() }?.let {
                        put(CrossSourceHintKeys.SERIES_TITLE, it)
                    }
                }
            }
            val signals = identity.currentSignals
            val resolvedSeason = seasonHint ?: identity.resolveSeasonHint(signals)
            val resolvedEp = episodeHint ?: identity.resolveEpisodeHint(signals)

            val attrKey = identity.attributionCacheKey
            mediaKeyIndex.link(
                session.media.mediaKey,
                attributionCacheKey = attrKey,
                folderCacheKey = identity.folderCacheKey,
            )
            val backend = commentBackend
            val attribution = withContext(Dispatchers.IO) {
                runSuspendCatching {
                    backend.resolveAttribution(
                        CommentAttributionRequest(
                            cacheKey = attrKey,
                            fileName = identity.cleanedFileName,
                            episodeHint = resolvedEp,
                            seasonHint = resolvedSeason,
                            externalIds = identity.metadataBag.externalIds,
                            externalHints = mergedHints,
                            signals = signals,
                            folderCacheKey = identity.folderCacheKey,
                        ),
                    )
                }.getOrNull()
            }
            if (attributionEpoch != startAttrEpoch) return attributionResult
            attributionResult = attribution
            onStateChanged()
            if (activeSettings.bangumiCommentsFeatureEnabled) {
                val episodeNum = attribution?.episodeSort?.toLong() ?: resolvedEp?.toLong()
                configureCommentPanel(attribution?.subjectId, episodeNum, attribution?.episodeId)
            }
            return attribution
        } finally {
            attributionInFlight = false
        }
    }

    /** 手动绑定评论条目（严格仅作用于评论域，绝不联动篡改弹幕）。 */
    suspend fun applyManualSubjectSelection(candidate: CommentSubjectCandidate) {
        val manualEpoch = ++attributionEpoch
        manualAttrEpoch++
        val signals = identity.currentSignals
        val attrKey = identity.attributionCacheKey
        val manualEpHint = identity.resolveEpisodeHint(signals)
        val backend = commentBackend
        val updated = withContext(Dispatchers.IO) {
            backend.resolveAttribution(
                CommentAttributionRequest(
                    cacheKey = attrKey,
                    fileName = identity.cleanedFileName,
                    episodeHint = manualEpHint,
                    manualSubjectId = candidate.subjectId,
                    signals = signals,
                    folderCacheKey = identity.folderCacheKey,
                ),
            )
        }
        if (attributionEpoch != manualEpoch) return
        mediaKeyIndex.link(
            session.media.mediaKey,
            attributionCacheKey = attrKey,
            folderCacheKey = identity.folderCacheKey,
        )
        attributionResult = updated
        onStateChanged()
        val ep = updated.episodeSort?.toLong()
            ?: identity.resolveLocalNumericEpisode(signals)?.toLong()
        configureCommentPanel(updated.subjectId, ep, updated.episodeId)
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.anime_toast_comment_bound,
                "Bound ${backend.displayName} comments: ${candidate.title}",
                backend.displayName,
                candidate.title,
            ),
        )
    }

    /** 显式将本集设为无评论条目（持久化单集置空标记，清理非手动目录缓存，绝不联动弹幕）。 */
    suspend fun applyManualClear() {
        val clearEpoch = ++attributionEpoch
        manualAttrEpoch++
        val attrKey = identity.attributionCacheKey
        val folderCacheKey = identity.folderCacheKey
        val backend = commentBackend
        withContext(Dispatchers.IO) {
            backend.saveExplicitEmpty(attrKey, folderCacheKey)
            mediaKeyIndex.link(
                session.media.mediaKey,
                attributionCacheKey = attrKey,
                folderCacheKey = folderCacheKey,
            )
        }
        if (attributionEpoch != clearEpoch) return
        attributionResult = CommentAttributionResult(
            providerId = backend.providerId,
            subjectId = null,
            episodeId = null,
            episodeSort = null,
            episodeTitle = null,
            subjectTitle = null,
            source = CommentAttributionSource.MANUAL_EMPTY,
            conflict = false,
            candidates = emptyList(),
        )
        configureCommentPanel(subjectId = null, episodeNumber = null, remoteEpisodeId = null)
        onStateChanged()
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.anime_toast_comment_cleared,
                "Set to no comments for this episode",
            ),
        )
    }

    /** 撤销单集评论置空覆盖并立即重新自动匹配评论条目。 */
    suspend fun resetManualClearAndRematch() {
        val resetEpoch = ++attributionEpoch
        manualAttrEpoch = 0L
        val attrKey = identity.attributionCacheKey
        val backend = commentBackend
        withContext(Dispatchers.IO) {
            backend.clearManualOverride(attrKey)
        }
        if (attributionEpoch != resetEpoch) return
        attributionResult = null
        commentConfigured = false
        commentUiState.deactivate()
        onStateChanged()
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.anime_toast_comment_reset_auto,
                "Restoring automatic comment match…",
            ),
        )
        ensureAttribution()
    }

    private fun persistManualCommentEpisodeSelection(ref: CommentEpisodeRef) {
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
            onStateChanged()
        }
        if (!subjectId.isNullOrBlank()) {
            val attrKey = identity.attributionCacheKey
            val title = currentAttr?.subjectTitle.orEmpty()
            val backend = commentBackend
            scope.launch(Dispatchers.IO) {
                backend.saveManualEpisodeSelection(
                    cacheKey = attrKey,
                    subjectId = subjectId,
                    subjectTitle = title,
                    episode = ref,
                )
                mediaKeyIndex.link(
                    session.media.mediaKey,
                    attributionCacheKey = attrKey,
                    folderCacheKey = identity.folderCacheKey,
                )
            }
        }
    }

    private fun configureCommentPanel(
        subjectId: String?,
        episodeNumber: Long?,
        remoteEpisodeId: String? = null,
    ) {
        lastCommentSubjectId = subjectId
        lastCommentEpisodeNumber = episodeNumber
        lastCommentRemoteEpisodeId = remoteEpisodeId
        val resolvedEpisode = episodeNumber?.takeIf { it > 0L } ?: 1L
        val localEpisode = LocalCommentEpisode(
            id = resolvedEpisode,
            number = resolvedEpisode,
            title = null,
            remoteEpisodeId = remoteEpisodeId?.takeIf { it.isNotBlank() },
        )
        commentUiState.configure(
            key = resolvedEpisode,
            subject = subjectId,
            episodes = listOf(localEpisode),
            active = activeSettings.bangumiCommentsFeatureEnabled && !subjectId.isNullOrBlank() && isCommentUiVisible,
            preferredEpisodeId = localEpisode.id,
        )
        commentConfigured = true
    }

    @Composable
    fun PortraitCompanionContent(modifier: Modifier) {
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
        val imageRenderConfig by commentBackend.imageRenderConfigFlow.collectAsStateWithLifecycle()
        EpisodeCommentPanel(
            state = commentUiState,
            configured = commentConfigured,
            listState = listState,
            expanded = !collapsed,
            onExpandedChange = { nextExpanded ->
                userToggledPortraitCollapse = true
                mutablePortraitCompanionCollapsed.value = !nextExpanded
                syncVisibility()
            },
            modifier = modifier,
            providerDisplayName = commentBackend.displayName,
            imageRenderConfig = imageRenderConfig,
            imageLoader = imageLoader,
            attributionSummary = summary,
            isManuallyCleared = isManuallyCleared,
            isDrawer = false,
            isTv = false,
            collapsible = true,
            onChangeSubject = onOpenSubjectPicker,
            onClearMatch = { scope.launch { applyManualClear() } },
            onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
            onSelectRemoteEpisode = ::persistManualCommentEpisodeSelection,
        )
    }

    @Composable
    fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    ) {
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
        val imageRenderConfig by commentBackend.imageRenderConfigFlow.collectAsStateWithLifecycle()
        EpisodeCommentPanel(
            state = commentUiState,
            configured = commentConfigured,
            listState = listState,
            expanded = true,
            onExpandedChange = {},
            modifier = modifier,
            providerDisplayName = commentBackend.displayName,
            imageRenderConfig = imageRenderConfig,
            imageLoader = imageLoader,
            attributionSummary = summary,
            isManuallyCleared = isManuallyCleared,
            isDrawer = true,
            isTv = isTv,
            onChangeSubject = onOpenSubjectPicker,
            onClearMatch = { scope.launch { applyManualClear() } },
            onResetAutoMatch = { scope.launch { resetManualClearAndRematch() } },
            onSelectRemoteEpisode = ::persistManualCommentEpisodeSelection,
            onCloseDrawer = wrappedClose,
        )
    }

    fun release() {
        commentUiState.deactivate()
    }

    private fun selectHttpClient(
        insecureOriginUrls: Set<String>,
        proxyUrl: String?,
    ) = if (insecureOriginUrls.isNotEmpty()) {
        httpClientProvider.createOriginScopedTlsClient(
            insecureOriginUrls = insecureOriginUrls,
            followRedirects = false,
            proxyUrl = proxyUrl,
        )
    } else {
        httpClientProvider.createStrictClient(followRedirects = false, proxyUrl = proxyUrl)
    }

    private fun createBackendAndLoader(
        settings: AnimePluginSettings,
    ): Pair<CommentSourceBackend, CommentImageLoader> {
        backendFactory?.let { return it(settings) }
        val ep = settings.bangumiDataSource.endpoints()
        val proxy = settings.normalizedNetworkProxyUrl()
        val insecureOrigins = settings.bangumiDataSource.insecureOriginUrls()
        val gwEndpoint = if (ep.preset == BangumiSourcePreset.GATEWAY) {
            BangumiGatewayEndpoint(httpClient = selectHttpClient(insecureOriginUrls = emptySet(), proxyUrl = proxy))
        } else null
        val catalog = BangumiCatalogApi(
            httpClient = selectHttpClient(insecureOriginUrls = insecureOrigins, proxyUrl = proxy),
            baseUrl = ep.apiBaseUrl,
            gatewayEndpoint = gwEndpoint,
        )
        val provider = BangumiCommentProvider(
            api = BangumiCommentApi(
                httpClient = selectHttpClient(insecureOriginUrls = insecureOrigins, proxyUrl = proxy),
                officialBaseUrl = ep.apiBaseUrl,
                nextBaseUrl = ep.nextApiBaseUrl,
                gatewayEndpoint = gwEndpoint,
            ),
            isEnabled = { activeSettings.bangumiCommentsFeatureEnabled },
            allowedAvatarHosts = ep.allowedAvatarHosts,
            imageBaseUrl = ep.imageBaseUrl,
        )
        val backend = BangumiCommentBackend(
            catalog = catalog,
            commentProvider = provider,
            cacheRepository = attributionCacheRepo,
            endpoints = ep,
            allowCustomImageTls = insecureOrigins.isNotEmpty(),
            observeScope = scope,
            displayName = "Bangumi",
        )
        return backend to BangumiCommentImageLoader()
    }

    @Composable
    private fun buildAttributionSummary(result: CommentAttributionResult?): String? {
        if (result == null) return null
        if (result.isExplicitlyEmpty) {
            return stringResource(R.string.anime_comment_cleared_summary)
        }
        val base = result.subjectTitle?.takeIf { it.isNotBlank() } ?: return null
        val epText = result.episodeSort?.let {
            val formatted = if (it % 1.0 == 0.0) it.toLong().toString() else it.toString()
            stringResource(R.string.anime_episode_number_short, formatted)
        }
        val core = listOfNotNull(base, epText).joinToString(" · ")
        return if (result.conflict) {
            stringResource(R.string.anime_attribution_summary_conflict, core)
        } else {
            core
        }
    }
}
