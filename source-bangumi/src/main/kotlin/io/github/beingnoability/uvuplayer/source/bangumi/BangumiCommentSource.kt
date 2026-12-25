package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentAuthor
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentGranularity
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentPage
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentReply
import io.github.beingnoability.uvuplayer.ext.comment.CommentReplyMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.CommentTarget
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.FieldVisibilityCondition
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SettingChoiceOption
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsValidationError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

const val BANGUMI_SOURCE_ID: String = "bangumi"

private const val KEY_PRESET = "preset"
private const val KEY_CUSTOM_SITE_URL = "custom_site_url"
private const val KEY_CUSTOM_API_URL = "custom_api_url"
private const val KEY_CUSTOM_NEXT_API_URL = "custom_next_api_url"
private const val KEY_CUSTOM_IMAGE_URL = "custom_image_url"
private const val KEY_ALLOW_SELF_SIGNED = "allow_self_signed_tls"

class BangumiCommentSourceFactory : CommentSourceFactory {
    override val sourceId: String = BANGUMI_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Bangumi", zh = "Bangumi 番组计划")
    override val defaultPriority: Int = 10
    override val defaultEnabled: Boolean = true

    override fun create(context: SourceRuntimeContext): CommentSource = BangumiCommentSource(context)
}

class BangumiMediaPolicy(
    private val allowedImageHosts: Set<String>,
    private val insecureOrigins: Set<String>,
    private val proxyUrl: String?,
    override val policyVersion: Int,
) : CommentMediaPolicy {
    override fun evaluateImageUrl(url: String): CommentImageUrlDecision =
        bangumiContentImageUrlPolicy(url, allowedImageHosts)

    override fun requestHeaders(url: String): Map<String, String> =
        bangumiImageRequestHeaders(url)

    override fun insecureImageOrigins(): Set<String> = insecureOrigins

    override fun proxyOverride(): String? = proxyUrl?.takeIf { it.isNotBlank() }
}

class BangumiCommentSource(
    private val runtime: SourceRuntimeContext,
) : CommentSource {

    override val sourceId: String = BANGUMI_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Bangumi", zh = "Bangumi 番组计划")
    override val defaultPriority: Int = 10

    override val capabilities: CommentSourceCapabilities = CommentSourceCapabilities(
        granularity = CommentGranularity.EPISODE,
        paginationMode = CommentPaginationMode.ALL_AT_ONCE,
        replyMode = CommentReplyMode.INLINE,
        supportedSorts = setOf(CommentSortOrder.DEFAULT, CommentSortOrder.HOT, CommentSortOrder.LATEST),
        serverSideSort = false,
        supportsDirectSubjectIdSearch = true,
        externalIdNamespaces = setOf("bangumi"),
    )

    override val settingsSchema: SourceSettingsSchema = SourceSettingsSchema(
        fields = listOf(
            SourceSettingField.SingleChoice(
                key = KEY_PRESET,
                label = LocalizedText("Bangumi Server Preset", "Bangumi 服务线路"),
                description = LocalizedText(
                    "Built-in gateway provides direct connectivity and auto-falls back to official on outage.",
                    "内置网关支持直连并在故障时自动回落官方接口；也可切为官方直连或自建镜像。",
                ),
                options = listOf(
                    SettingChoiceOption(BangumiSourcePreset.GATEWAY.name, LocalizedText("Built-in Gateway", "内置网关（推荐）")),
                    SettingChoiceOption(BangumiSourcePreset.OFFICIAL.name, LocalizedText("Official Bangumi", "Bangumi 官方")),
                    SettingChoiceOption(BangumiSourcePreset.CUSTOM.name, LocalizedText("Custom Mirror", "自定义镜像")),
                ),
                defaultValue = BangumiSourcePreset.GATEWAY.name,
            ),
            SourceSettingField.HttpsEndpoint(
                key = KEY_CUSTOM_SITE_URL,
                label = LocalizedText("Custom Site URL", "自定义站点地址"),
                defaultUrl = OFFICIAL_BANGUMI_ENDPOINTS.siteBaseUrl,
                placeholder = LocalizedText("https://bgm.tv", "https://bgm.tv"),
                visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM.name)),
            ),
            SourceSettingField.HttpsEndpoint(
                key = KEY_CUSTOM_API_URL,
                label = LocalizedText("Custom v0 API URL", "自定义 v0 API 地址"),
                defaultUrl = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
                placeholder = LocalizedText("https://api.bgm.tv", "https://api.bgm.tv"),
                visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM.name)),
            ),
            SourceSettingField.HttpsEndpoint(
                key = KEY_CUSTOM_NEXT_API_URL,
                label = LocalizedText("Custom Next API URL", "自定义 Next API 地址"),
                defaultUrl = OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
                placeholder = LocalizedText("https://next.bgm.tv/p1", "https://next.bgm.tv/p1"),
                visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM.name)),
            ),
            SourceSettingField.HttpsEndpoint(
                key = KEY_CUSTOM_IMAGE_URL,
                label = LocalizedText("Custom Image CDN URL", "自定义图片 CDN 地址"),
                defaultUrl = OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
                placeholder = LocalizedText("https://lain.bgm.tv", "https://lain.bgm.tv"),
                allowSelfSignedToggleKey = KEY_ALLOW_SELF_SIGNED,
                allowSelfSignedLabel = LocalizedText(
                    "Allow self-signed HTTPS for custom Bangumi mirror",
                    "允许此自定义 Bangumi 镜像使用自签 HTTPS 证书",
                ),
                allowSelfSignedDefault = false,
                visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM.name)),
            ),
        ),
    )

    private data class ActiveStack(
        val endpoints: BangumiEndpointConfig,
        val allowSelfSigned: Boolean,
        val proxyUrl: String,
        val catalog: BangumiCatalogApi,
        val commentProvider: BangumiCommentProvider,
        val resolver: StandaloneBangumiAttributionResolver,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // 单集持久化由宿主 CommentBindingStore 唯一托管；此处仅保留进程内内存目录共识缓存，避免私有写盘导致清缓存/删历史/重匹脑裂
    private val cacheRepository = BangumiAttributionCacheRepository(storage = InMemorySourceKeyValueStore())
    private val policyVersion = AtomicInteger(1)
    private val mutableMediaPolicy = MutableStateFlow<CommentMediaPolicy>(
        BangumiMediaPolicy(
            allowedImageHosts = GATEWAY_BANGUMI_ENDPOINTS.allowedAvatarHosts,
            insecureOrigins = emptySet(),
            proxyUrl = null,
            policyVersion = 1,
        ),
    )
    override val mediaPolicyFlow: StateFlow<CommentMediaPolicy> = mutableMediaPolicy.asStateFlow()

    @Volatile
    private var lastConfigValues: Map<String, String> = emptyMap()

    @Volatile
    private var lastInsecureOrigins: Set<String> = emptySet()

    @Volatile
    private var stack: ActiveStack

    private var fallbackObserverJob: Job? = null

    init {
        lastConfigValues = emptyMap()
        stack = buildStack(emptyMap(), runtime.sharedProxyUrlFlow.value)
        attachFallbackObserver(stack)
        scope.launch {
            var first = true
            runtime.sharedProxyUrlFlow.collect { proxy ->
                if (first) {
                    first = false
                    return@collect
                }
                rebuildStack(lastConfigValues, proxy)
            }
        }
    }

    override suspend fun onSettingsChanged(values: Map<String, String>, secrets: Map<String, String>) {
        lastConfigValues = values
        rebuildStack(values, runtime.sharedProxyUrlFlow.value)
    }

    override fun validateSettings(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): List<SourceSettingsValidationError> {
        val preset = values[KEY_PRESET]?.let { runCatching { BangumiSourcePreset.valueOf(it) }.getOrNull() }
            ?: BangumiSourcePreset.GATEWAY
        if (preset != BangumiSourcePreset.CUSTOM) return emptyList()
        val errors = mutableListOf<SourceSettingsValidationError>()
        listOf(
            KEY_CUSTOM_SITE_URL to values[KEY_CUSTOM_SITE_URL].orEmpty(),
            KEY_CUSTOM_API_URL to values[KEY_CUSTOM_API_URL].orEmpty(),
            KEY_CUSTOM_NEXT_API_URL to values[KEY_CUSTOM_NEXT_API_URL].orEmpty(),
            KEY_CUSTOM_IMAGE_URL to values[KEY_CUSTOM_IMAGE_URL].orEmpty(),
        ).forEach { (key, url) ->
            val validation = parseHttpsBaseUrl(url)
            if (!validation.isValid) {
                val reason = validation.errorMessage
                errors += SourceSettingsValidationError(
                    fieldKey = key,
                    message = LocalizedText(
                        en = "Invalid HTTPS URL (${reason?.en ?: "invalid"}).",
                        zh = "HTTPS 地址无效（${reason?.zh ?: "格式错误"}）。",
                    ),
                )
            }
        }
        return errors
    }

    private suspend fun rebuildStack(values: Map<String, String>, proxyUrl: String) {
        val prevInsecure = lastInsecureOrigins
        BangumiGatewayRequestGate.resetHealthState(clearRateLimit = true)
        val next = buildStack(values, proxyUrl)
        stack = next
        attachFallbackObserver(next)
        val removed = prevInsecure - lastInsecureOrigins
        removed.forEach(runtime::evictInsecureOrigin)
    }

    private fun buildStack(values: Map<String, String>, proxyUrl: String): ActiveStack {
        val preset = values[KEY_PRESET]?.let { runCatching { BangumiSourcePreset.valueOf(it) }.getOrNull() }
            ?: BangumiSourcePreset.GATEWAY
        val endpoints = resolveBangumiEndpoints(
            preset = preset,
            customSiteBaseUrl = values[KEY_CUSTOM_SITE_URL].orEmpty(),
            customApiBaseUrl = values[KEY_CUSTOM_API_URL].orEmpty(),
            customNextApiBaseUrl = values[KEY_CUSTOM_NEXT_API_URL].orEmpty(),
            customImageBaseUrl = values[KEY_CUSTOM_IMAGE_URL].orEmpty(),
        )
        val allowSelfSigned = preset == BangumiSourcePreset.CUSTOM &&
            values[KEY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
        val insecureOrigins = if (allowSelfSigned) {
            setOf(endpoints.siteBaseUrl, endpoints.apiBaseUrl, endpoints.nextApiBaseUrl, endpoints.imageBaseUrl)
                .filter { it.isNotBlank() }
                .toSet()
        } else {
            emptySet()
        }
        lastInsecureOrigins = insecureOrigins
        val http = runtime.httpClient(
            insecureOriginUrls = insecureOrigins,
            followRedirects = false,
            proxyOverride = proxyUrl.takeIf { it.isNotBlank() },
        )
        val gwEndpoint = if (preset == BangumiSourcePreset.GATEWAY) {
            BangumiGatewayEndpoint(httpClient = http)
        } else {
            null
        }
        val allowNextFallback = preset != BangumiSourcePreset.CUSTOM
        val catalog = BangumiCatalogApi(
            httpClient = http,
            baseUrl = endpoints.apiBaseUrl,
            gatewayEndpoint = gwEndpoint,
            nextApiFallbackBaseUrl = if (allowNextFallback) OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl else null,
        )
        val commentApi = BangumiCommentApi(
            httpClient = http,
            officialBaseUrl = endpoints.apiBaseUrl,
            nextBaseUrl = endpoints.nextApiBaseUrl,
            gatewayEndpoint = gwEndpoint,
            allowNextEpisodesFallback = allowNextFallback,
        )
        val commentProvider = BangumiCommentProvider(
            api = commentApi,
            allowedAvatarHosts = endpoints.allowedAvatarHosts,
            imageBaseUrl = endpoints.imageBaseUrl,
        )
        val resolver = StandaloneBangumiAttributionResolver(
            catalog = catalog,
            commentProvider = commentProvider,
            cacheRepository = cacheRepository,
        )
        val built = ActiveStack(
            endpoints = endpoints,
            allowSelfSigned = allowSelfSigned,
            proxyUrl = proxyUrl,
            catalog = catalog,
            commentProvider = commentProvider,
            resolver = resolver,
        )
        publishMediaPolicy(built, usedOfficialFallback = false)
        return built
    }

    private fun attachFallbackObserver(active: ActiveStack) {
        fallbackObserverJob?.cancel()
        fallbackObserverJob = scope.launch {
            active.commentProvider.usedOfficialFallbackFlow.collect { usedFallback ->
                publishMediaPolicy(active, usedOfficialFallback = usedFallback)
            }
        }
    }

    private fun publishMediaPolicy(active: ActiveStack, usedOfficialFallback: Boolean) {
        val gatewayFallbackActive = active.endpoints.preset == BangumiSourcePreset.GATEWAY &&
            (BangumiGatewayRequestGate.isGatewayCircuitOpen() || usedOfficialFallback)
        val allowedHosts = if (gatewayFallbackActive) {
            active.endpoints.allowedAvatarHosts + OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts
        } else {
            active.endpoints.allowedAvatarHosts
        }
        val insecure = if (active.allowSelfSigned) setOf(active.endpoints.imageBaseUrl) else emptySet()
        mutableMediaPolicy.value = BangumiMediaPolicy(
            allowedImageHosts = allowedHosts,
            insecureOrigins = insecure,
            proxyUrl = active.proxyUrl,
            policyVersion = policyVersion.incrementAndGet(),
        )
    }

    override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
        val active = stack
        val manualSubjectLong = context.manualSubjectId?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val externalSubjectLong = (
            context.externalIds["bangumi"]
                ?: context.externalHints[StandardHintKeys.externalId("bangumi")]
            )?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val hintTitle = context.externalHints[StandardHintKeys.SERIES_TITLE]?.trim()?.takeIf { it.isNotEmpty() }
        val hintBangumiUrl = context.externalHints[StandardHintKeys.externalUrl("bangumi")]?.trim()?.takeIf { it.isNotEmpty() }

        val raw = active.resolver.resolve(
            StandaloneAttributionRequest(
                fileName = context.fileName,
                dandanAnimeTitle = hintTitle,
                dandanBangumiUrl = hintBangumiUrl,
                episodeHint = context.episodeHint,
                seasonHint = context.seasonHint,
                externalSubjectId = externalSubjectLong,
                manualSubjectId = manualSubjectLong,
                signals = context.signals,
                folderCacheKey = context.folderCacheKey,
            ),
        )
        // 仅当条目本身歧义/低分或未命中时才判定整条低置信静音；确定性条目仅分集重号冲突（episodeConflict）时保留条目供用户选集纠偏
        val isLowConfidence = raw.subjectConflict || raw.subjectId == null || raw.subjectId <= 0L
        val hints = if (isLowConfidence) {
            emptyMap()
        } else {
            buildMap {
                raw.subjectId.takeIf { it > 0L }?.let { put(StandardHintKeys.externalId("bangumi"), it.toString()) }
                raw.animeTitle?.takeIf { it.isNotBlank() }?.let { put(StandardHintKeys.SERIES_TITLE, it) }
            }
        }
        return CommentAttributionResult(
            sourceId = sourceId,
            subjectId = if (isLowConfidence) null else raw.subjectId.takeIf { it > 0L }?.toString(),
            episodeId = if (isLowConfidence) null else raw.episodeId?.takeIf { it > 0L }?.toString(),
            episodeSort = if (isLowConfidence) null else raw.episodeSort,
            episodeTitle = if (isLowConfidence) null else raw.episodeTitle,
            subjectTitle = if (isLowConfidence) null else raw.animeTitle,
            origin = raw.source.toAttributionOrigin(),
            conflict = raw.conflict,
            confidence = if (isLowConfidence) MatchConfidence.LOW else MatchConfidence.HIGH,
            candidates = raw.candidates.map(BangumiCandidate::toCommentCandidate),
            publishedHints = hints,
        )
    }

    override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return emptyList()
        val catalog = stack.catalog
        val subjectId = trimmed.toLongOrNull()
        val found = if (subjectId != null && subjectId > 0L) {
            listOfNotNull(catalog.getSubject(subjectId))
        } else {
            catalog.search(trimmed, limit = limit, types = listOf(2, 6))
        }
        return found.map(BangumiCandidate::toCommentCandidate)
    }

    override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> {
        val numericId = subjectId.toLongOrNull()?.takeIf { it > 0L } ?: return emptyList()
        if (refresh) BangumiGatewayRequestGate.resetHealthState(clearRateLimit = false)
        return stack.commentProvider.resolveEpisodes(numericId, refresh)
            .filter { it.type == 0 || it.type == 1 }
            .map(BangumiEpisodeRef::toCommentEpisodeRef)
    }

    override suspend fun fetchComments(
        target: CommentTarget,
        sort: CommentSortOrder,
        cursor: String?,
        refresh: Boolean,
    ): CommentPage {
        val active = stack
        val epId = when (target) {
            is CommentTarget.Episode -> target.episodeId.toLongOrNull()?.takeIf { it > 0L }
            is CommentTarget.Subject -> null
        } ?: return CommentPage(emptyList())
        if (refresh) BangumiGatewayRequestGate.resetHealthState(clearRateLimit = false)
        val threads = active.commentProvider.getEpisodeComments(epId, refresh)
        publishMediaPolicy(active, active.commentProvider.usedOfficialFallbackFlow.value)
        return CommentPage(
            threads = threads.map(BangumiEpisodeCommentThread::toCommentThread),
            nextCursor = null,
            totalCount = threads.size,
        )
    }

    override fun mapLocalEpisode(
        localEpisodeNumber: Long,
        remoteEpisodes: List<CommentEpisodeRef>,
        episodeOffset: Long,
    ): CommentEpisodeMapping {
        val bgmRefs = remoteEpisodes.mapNotNull { ref ->
            val numId = ref.id.toLongOrNull()?.takeIf { it > 0L } ?: return@mapNotNull null
            BangumiEpisodeRef(
                id = numId,
                type = if (ref.isSpecial) 1 else 0,
                sort = ref.sort,
                episodeNumber = ref.episodeNumber,
                title = ref.title,
                commentCount = ref.commentCount,
            )
        }
        return when (val mapped = mapBangumiEpisode(localEpisodeNumber, bgmRefs, BangumiEpisodeMapOptions(bangumiOffset = episodeOffset))) {
            is BangumiEpisodeMapping.Mapped -> CommentEpisodeMapping.Mapped(mapped.episode.toCommentEpisodeRef())
            BangumiEpisodeMapping.InvalidLocalEpisode -> CommentEpisodeMapping.InvalidLocalEpisode
            BangumiEpisodeMapping.NotFound -> CommentEpisodeMapping.NotFound
            BangumiEpisodeMapping.Conflict -> CommentEpisodeMapping.Conflict
        }
    }

    override suspend fun clearMemoryCache() {
        stack.commentProvider.clear()
        cacheRepository.clearAll()
    }

    override suspend fun resetTransientHealth() {
        BangumiGatewayRequestGate.resetHealthState(clearRateLimit = false)
    }

    override fun close() {
        scope.cancel()
    }
}

private fun BangumiAttributionSource.toAttributionOrigin(): CommentAttributionOrigin = when (this) {
    BangumiAttributionSource.MANUAL_OVERRIDE -> CommentAttributionOrigin.MANUAL_OVERRIDE
    BangumiAttributionSource.MANUAL_EMPTY -> CommentAttributionOrigin.MANUAL_EMPTY
    BangumiAttributionSource.EXTERNAL_METADATA -> CommentAttributionOrigin.EXTERNAL_METADATA
    BangumiAttributionSource.LOCAL_CACHE -> CommentAttributionOrigin.LOCAL_CACHE
    BangumiAttributionSource.DANDAN_BRIDGE -> CommentAttributionOrigin.CROSS_SOURCE_HINT
    BangumiAttributionSource.BANGUMI_SEARCH -> CommentAttributionOrigin.CATALOG_SEARCH
}

private fun BangumiCandidate.toCommentCandidate(): CommentSubjectCandidate = CommentSubjectCandidate(
    subjectId = subjectId.toString(),
    title = title,
    originalTitle = originalTitle,
    date = date,
    episodeCount = episodeCount,
)

private fun BangumiEpisodeRef.toCommentEpisodeRef(): CommentEpisodeRef = CommentEpisodeRef(
    id = id.toString(),
    isSpecial = type == 1,
    sort = sort,
    episodeNumber = episodeNumber,
    title = title,
    commentCount = commentCount,
)

private fun BangumiCommentAuthor.toCommentAuthor(): CommentAuthor = CommentAuthor(
    id = id.toString(),
    username = username,
    nickname = nickname,
    signature = signature,
    avatarUrl = avatarUrl,
)

private fun BangumiEpisodeCommentReply.toCommentReply(): CommentReply = CommentReply(
    id = id.toString(),
    author = author.toCommentAuthor(),
    createdAtSeconds = createdAtSeconds,
    content = content,
    relatedCommentId = relatedCommentId.toString(),
    replyToAuthorName = replyToAuthorName,
)

private fun BangumiEpisodeCommentThread.toCommentThread(): CommentThread = CommentThread(
    id = id.toString(),
    author = author.toCommentAuthor(),
    createdAtSeconds = createdAtSeconds,
    content = content,
    replies = replies.map(BangumiEpisodeCommentReply::toCommentReply),
    reactionCount = reactionCount,
)
