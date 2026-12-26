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
import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.github.beingnoability.uvuplayer.ext.settings.FieldVisibilityCondition
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SettingChoiceOption
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionErrorKind
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsValidationError
import io.ktor.http.HttpHeaders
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
private const val KEY_CUSTOM_GATEWAY_URL = "custom_gateway_url"
private const val KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED = "custom_gateway_allow_self_signed_tls"
private const val KEY_CUSTOM_GATEWAY_API_KEY = "custom_gateway_api_key"
private const val KEY_CUSTOM_GATEWAY_PROXY_IMAGES = "custom_gateway_proxy_images"
private const val KEY_CUSTOM_GATEWAY_IMAGE_URL = "custom_gateway_image_url"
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

class BangumiMediaPolicy internal constructor(
    private val allowedImageHosts: Set<String>,
    private val insecureOrigins: Set<String>,
    private val proxyUrl: String?,
    override val policyVersion: Int,
    private val gatewayImageAuth: GatewayImageAuthSpec? = null,
) : CommentMediaPolicy {
    override fun evaluateImageUrl(url: String): CommentImageUrlDecision =
        bangumiContentImageUrlPolicy(url, allowedImageHosts)

    override fun requestHeaders(url: String): Map<String, String> = buildMap {
        put(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
        val auth = gatewayImageAuth
        if (auth != null && auth.matches(url)) {
            put(HttpHeaders.Authorization, "Bearer ${auth.apiKey}")
        }
    }

    override fun insecureImageOrigins(): Set<String> = insecureOrigins

    override fun proxyOverride(): String? = proxyUrl?.takeIf { it.isNotBlank() }
}

class BangumiCommentSource internal constructor(
    private val runtime: SourceRuntimeContext,
    private val builtinGateway: BangumiBuiltinGatewaySpec,
    private val testConnectionTimeoutMs: Long = BANGUMI_TEST_CONNECTION_TIMEOUT_MS,
    private val officialApiBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
) : CommentSource {

    constructor(runtime: SourceRuntimeContext) : this(runtime, defaultBangumiBuiltinGatewaySpec())

    override val sourceId: String = BANGUMI_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Bangumi", zh = "Bangumi 番组计划")
    override val defaultPriority: Int = 10
    override val supportsConnectionTest: Boolean = true

    override val capabilities: CommentSourceCapabilities = CommentSourceCapabilities(
        granularity = CommentGranularity.EPISODE,
        paginationMode = CommentPaginationMode.ALL_AT_ONCE,
        replyMode = CommentReplyMode.INLINE,
        supportedSorts = setOf(CommentSortOrder.DEFAULT, CommentSortOrder.HOT, CommentSortOrder.LATEST),
        serverSideSort = false,
        supportsDirectSubjectIdSearch = true,
        externalIdNamespaces = setOf("bangumi"),
    )

    private val defaultPreset: BangumiSourcePreset =
        if (builtinGateway.isConfigured) BangumiSourcePreset.GATEWAY else BangumiSourcePreset.OFFICIAL

    override val settingsSchema: SourceSettingsSchema = buildSettingsSchema()

    private fun buildSettingsSchema(): SourceSettingsSchema {
        val presetOptions = buildList {
            if (builtinGateway.isConfigured) {
                add(SettingChoiceOption(BangumiSourcePreset.GATEWAY.name, LocalizedText("Built-in Gateway (Recommended)", "内置网关（推荐）")))
            }
            add(SettingChoiceOption(BangumiSourcePreset.OFFICIAL.name, LocalizedText("Official Bangumi", "Bangumi 官方")))
            add(SettingChoiceOption(BangumiSourcePreset.CUSTOM_GATEWAY.name, LocalizedText("Custom cfdanban Gateway", "自建 cfdanban 网关")))
            add(SettingChoiceOption(BangumiSourcePreset.CUSTOM.name, LocalizedText("Custom Mirror", "自定义镜像")))
        }
        val presetDescription = if (builtinGateway.isConfigured) {
            LocalizedText(
                "Built-in gateway provides direct connectivity and auto-falls back to official on outage.",
                "内置网关支持直连并在故障时自动回落官方接口；也可切换官方直连、自建 cfdanban 网关或自定义镜像。",
            )
        } else {
            LocalizedText(
                "Connect directly to official Bangumi, a self-hosted cfdanban gateway, or a custom mirror.",
                "默认直连 Bangumi 官方接口；也可切换自建 cfdanban 网关或自定义镜像。",
            )
        }
        return SourceSettingsSchema(
            fields = listOf(
                SourceSettingField.SingleChoice(
                    key = KEY_PRESET,
                    label = LocalizedText("Bangumi Server Preset", "Bangumi 服务线路"),
                    description = presetDescription,
                    options = presetOptions,
                    defaultValue = defaultPreset.name,
                ),
                SourceSettingField.HttpsEndpoint(
                    key = KEY_CUSTOM_GATEWAY_URL,
                    label = LocalizedText("Bangumi Gateway URL", "Bangumi 网关地址"),
                    description = LocalizedText(
                        "Single-domain path prefix (e.g. https://api.example.com/bgm) or subdomain (https://bgm.example.com). Derives /v0 and /p1 automatically.",
                        "支持单域名路径前缀（如 https://api.example.com/bgm）或独立子域名（https://bgm.example.com），自动派生 /v0 与 /p1 路径。",
                    ),
                    defaultUrl = "",
                    placeholder = LocalizedText("https://api.example.com/bgm", "https://api.example.com/bgm"),
                    allowSelfSignedToggleKey = KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED,
                    allowSelfSignedLabel = LocalizedText(
                        "Allow self-signed HTTPS for this custom gateway",
                        "允许此自建网关使用自签 HTTPS 证书",
                    ),
                    allowSelfSignedDefault = false,
                    visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM_GATEWAY.name)),
                ),
                SourceSettingField.Secret(
                    key = KEY_CUSTOM_GATEWAY_API_KEY,
                    label = LocalizedText("Gateway API Key", "网关 API Key"),
                    description = LocalizedText(
                        "Sent as Authorization: Bearer <key> and stored encrypted in device keystore.",
                        "以 Authorization: Bearer 方式鉴权，并使用系统密钥库加密存储。",
                    ),
                    placeholder = LocalizedText("Enter cfdanban Gateway Key", "输入 cfdanban 网关密钥"),
                    visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM_GATEWAY.name)),
                ),
                SourceSettingField.Toggle(
                    key = KEY_CUSTOM_GATEWAY_PROXY_IMAGES,
                    label = LocalizedText("Proxy images through gateway", "通过网关代理图片"),
                    description = LocalizedText(
                        "Disabled by default (loads images directly from lain.bgm.tv to save Workers quota). Enable only if ENABLE_LAIN_PROXY=true on your gateway.",
                        "默认关闭（图片直连 lain.bgm.tv 以节省 Workers 配额）；仅在自建网关开启 ENABLE_LAIN_PROXY=true 时开启。",
                    ),
                    defaultValue = false,
                    visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM_GATEWAY.name)),
                    advanced = true,
                ),
                SourceSettingField.HttpsEndpoint(
                    key = KEY_CUSTOM_GATEWAY_IMAGE_URL,
                    label = LocalizedText("Custom Image Gateway URL (Optional)", "自定义图片网关地址（可选）"),
                    description = LocalizedText(
                        "Leave blank to derive <Gateway URL>/lain when image proxying is enabled, or set a dedicated LAIN_HOST subdomain.",
                        "开启图片代理时留空默认使用 <网关地址>/lain，或填写独立图片子域名（如 https://lain.example.com）。",
                    ),
                    defaultUrl = "",
                    placeholder = LocalizedText("https://lain.example.com", "https://lain.example.com"),
                    visibleWhen = FieldVisibilityCondition(KEY_PRESET, setOf(BangumiSourcePreset.CUSTOM_GATEWAY.name)),
                    advanced = true,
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
    }

    private data class ActiveStack(
        val endpoints: BangumiEndpointConfig,
        val allowSelfSigned: Boolean,
        val proxyUrl: String,
        val gatewayImageAuth: GatewayImageAuthSpec?,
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
            allowedImageHosts = OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts,
            insecureOrigins = emptySet(),
            proxyUrl = null,
            policyVersion = 1,
        ),
    )
    override val mediaPolicyFlow: StateFlow<CommentMediaPolicy> = mutableMediaPolicy.asStateFlow()

    @Volatile
    private var lastConfigValues: Map<String, String> = emptyMap()

    @Volatile
    private var lastConfigSecrets: Map<String, String> = emptyMap()

    @Volatile
    private var lastInsecureOrigins: Set<String> = emptySet()

    @Volatile
    private var stack: ActiveStack

    private var fallbackObserverJob: Job? = null

    init {
        val initialProxy = runtime.sharedProxyUrlFlow.value
        lastConfigValues = emptyMap()
        lastConfigSecrets = emptyMap()
        stack = buildStack(emptyMap(), emptyMap(), initialProxy)
        attachFallbackObserver(stack)
        scope.launch {
            var observedProxy = initialProxy
            runtime.sharedProxyUrlFlow.collect { proxy ->
                if (proxy == observedProxy) return@collect
                observedProxy = proxy
                rebuildStack(lastConfigValues, lastConfigSecrets, proxy)
            }
        }
    }

    override suspend fun onSettingsChanged(values: Map<String, String>, secrets: Map<String, String>) {
        lastConfigValues = values
        lastConfigSecrets = secrets
        rebuildStack(values, secrets, runtime.sharedProxyUrlFlow.value)
    }

    override suspend fun testConnection(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): SourceConnectionTestResult {
        val validationErrors = validateSettings(values, secrets)
        if (validationErrors.isNotEmpty()) {
            return SourceConnectionTestResult.Failure(
                message = validationErrors.first().message,
                kind = SourceConnectionErrorKind.INVALID_CONFIG,
            )
        }
        val preset = resolveEffectivePreset(values[KEY_PRESET])
        val activeInsecure = lastInsecureOrigins
        val spec = when (preset) {
            BangumiSourcePreset.GATEWAY -> {
                if (!builtinGateway.isConfigured) {
                    return SourceConnectionTestResult.Failure(
                        message = LocalizedText(
                            en = "Built-in gateway is not configured in this build.",
                            zh = "当前构建未配置内置网关。",
                        ),
                        kind = SourceConnectionErrorKind.INVALID_CONFIG,
                    )
                }
                BangumiConnectionProbeSpec(
                    isGatewayMode = true,
                    baseUrl = builtinGateway.normalizedBaseUrl,
                    bearerKey = builtinGateway.apiKey,
                    activeInsecureOrigins = activeInsecure,
                )
            }
            BangumiSourcePreset.CUSTOM_GATEWAY -> {
                val gwUrl = normalizeBangumiGatewayBaseUrl(values[KEY_CUSTOM_GATEWAY_URL].orEmpty())
                val gwKey = secrets[KEY_CUSTOM_GATEWAY_API_KEY].orEmpty().trim()
                val allowSelfSigned = values[KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
                val draftInsecure = if (allowSelfSigned && gwUrl.isNotBlank() && !isOfficialLainUrl(gwUrl)) {
                    setOf(gwUrl)
                } else {
                    emptySet()
                }
                BangumiConnectionProbeSpec(
                    isGatewayMode = true,
                    baseUrl = gwUrl,
                    bearerKey = gwKey,
                    draftInsecureOrigins = draftInsecure,
                    activeInsecureOrigins = activeInsecure,
                )
            }
            BangumiSourcePreset.OFFICIAL -> BangumiConnectionProbeSpec(
                isGatewayMode = false,
                baseUrl = officialApiBaseUrl,
                activeInsecureOrigins = activeInsecure,
            )
            BangumiSourcePreset.CUSTOM -> {
                val customApi = parseHttpsBaseUrl(values[KEY_CUSTOM_API_URL].orEmpty()).normalizedUrl
                    ?: OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl
                val allowSelfSigned = values[KEY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
                val draftInsecure = if (allowSelfSigned && customApi.isNotBlank() && !isOfficialLainUrl(customApi)) {
                    setOf(customApi)
                } else {
                    emptySet()
                }
                BangumiConnectionProbeSpec(
                    isGatewayMode = false,
                    baseUrl = customApi,
                    draftInsecureOrigins = draftInsecure,
                    activeInsecureOrigins = activeInsecure,
                )
            }
        }
        return BangumiConnectionTester.test(runtime, spec, timeoutMs = testConnectionTimeoutMs)
    }

    override fun validateSettings(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): List<SourceSettingsValidationError> {
        val preset = resolveEffectivePreset(values[KEY_PRESET])
        val errors = mutableListOf<SourceSettingsValidationError>()
        when (preset) {
            BangumiSourcePreset.CUSTOM_GATEWAY -> {
                val gwUrl = normalizeBangumiGatewayBaseUrl(values[KEY_CUSTOM_GATEWAY_URL].orEmpty())
                val urlValidation = parseBangumiGatewayUrl(gwUrl)
                if (!urlValidation.isValid) {
                    errors += SourceSettingsValidationError(
                        fieldKey = KEY_CUSTOM_GATEWAY_URL,
                        message = LocalizedText(
                            en = "Invalid gateway URL (${urlValidation.errorMessage?.en ?: "invalid"}).",
                            zh = "网关地址无效（${urlValidation.errorMessage?.zh ?: "格式错误"}）。",
                        ),
                    )
                }
                val gwKey = secrets[KEY_CUSTOM_GATEWAY_API_KEY].orEmpty().trim()
                if (gwKey.isEmpty()) {
                    errors += SourceSettingsValidationError(
                        fieldKey = KEY_CUSTOM_GATEWAY_API_KEY,
                        message = LocalizedText("Gateway API Key is required.", "必须填写网关 API Key。"),
                    )
                } else if (gwKey.toByteArray(Charsets.UTF_8).size > MAX_BANGUMI_GATEWAY_KEY_BYTES) {
                    errors += SourceSettingsValidationError(
                        fieldKey = KEY_CUSTOM_GATEWAY_API_KEY,
                        message = LocalizedText(
                            "Gateway API Key must not exceed $MAX_BANGUMI_GATEWAY_KEY_BYTES bytes.",
                            "网关 API Key 长度不能超过 $MAX_BANGUMI_GATEWAY_KEY_BYTES 字节。",
                        ),
                    )
                }
                val proxyImages = values[KEY_CUSTOM_GATEWAY_PROXY_IMAGES]?.toBooleanStrictOrNull() == true
                val customImgUrl = values[KEY_CUSTOM_GATEWAY_IMAGE_URL].orEmpty().trim()
                if (proxyImages && customImgUrl.isNotEmpty()) {
                    val imgValidation = parseBangumiGatewayUrl(customImgUrl)
                    if (!imgValidation.isValid) {
                        errors += SourceSettingsValidationError(
                            fieldKey = KEY_CUSTOM_GATEWAY_IMAGE_URL,
                            message = LocalizedText(
                                en = "Invalid image gateway URL (${imgValidation.errorMessage?.en ?: "invalid"}).",
                                zh = "图片网关地址无效（${imgValidation.errorMessage?.zh ?: "格式错误"}）。",
                            ),
                        )
                    }
                }
            }
            BangumiSourcePreset.CUSTOM -> {
                listOf(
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
            }
            BangumiSourcePreset.GATEWAY, BangumiSourcePreset.OFFICIAL -> Unit
        }
        return errors
    }

    private fun resolveEffectivePreset(rawPreset: String?): BangumiSourcePreset {
        val parsed = rawPreset?.let { runCatching { BangumiSourcePreset.valueOf(it) }.getOrNull() }
            ?: defaultPreset
        if (parsed == BangumiSourcePreset.GATEWAY && !builtinGateway.isConfigured) {
            return BangumiSourcePreset.OFFICIAL
        }
        return parsed
    }

    private suspend fun rebuildStack(
        values: Map<String, String>,
        secrets: Map<String, String>,
        proxyUrl: String,
    ) {
        val prevInsecure = lastInsecureOrigins
        BangumiGatewayRequestGate.resetHealthState(clearRateLimit = true)
        val next = buildStack(values, secrets, proxyUrl)
        stack = next
        attachFallbackObserver(next)
        val removed = prevInsecure - lastInsecureOrigins
        removed.forEach(runtime::evictInsecureOrigin)
    }

    private fun buildStack(
        values: Map<String, String>,
        secrets: Map<String, String>,
        proxyUrl: String,
    ): ActiveStack {
        val preset = resolveEffectivePreset(values[KEY_PRESET])
        val proxyImages = preset == BangumiSourcePreset.CUSTOM_GATEWAY &&
            values[KEY_CUSTOM_GATEWAY_PROXY_IMAGES]?.toBooleanStrictOrNull() == true
        val customGwKey = secrets[KEY_CUSTOM_GATEWAY_API_KEY].orEmpty().trim()
        val endpoints = when (preset) {
            BangumiSourcePreset.GATEWAY -> resolveBangumiGatewayEndpoints(
                preset = BangumiSourcePreset.GATEWAY,
                gatewayBaseUrl = builtinGateway.normalizedBaseUrl,
                proxyImages = false,
            )
            BangumiSourcePreset.OFFICIAL -> OFFICIAL_BANGUMI_ENDPOINTS
            BangumiSourcePreset.CUSTOM_GATEWAY -> resolveBangumiGatewayEndpoints(
                preset = BangumiSourcePreset.CUSTOM_GATEWAY,
                gatewayBaseUrl = values[KEY_CUSTOM_GATEWAY_URL].orEmpty(),
                proxyImages = proxyImages,
                customImageBaseUrl = values[KEY_CUSTOM_GATEWAY_IMAGE_URL].orEmpty(),
            )
            BangumiSourcePreset.CUSTOM -> resolveBangumiMirrorEndpoints(
                customApiBaseUrl = values[KEY_CUSTOM_API_URL].orEmpty(),
                customNextApiBaseUrl = values[KEY_CUSTOM_NEXT_API_URL].orEmpty(),
                customImageBaseUrl = values[KEY_CUSTOM_IMAGE_URL].orEmpty(),
            )
        }
        val allowSelfSigned = when (preset) {
            BangumiSourcePreset.CUSTOM_GATEWAY ->
                values[KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
            BangumiSourcePreset.CUSTOM ->
                values[KEY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
            else -> false
        }
        val insecureOrigins = if (allowSelfSigned) {
            buildSet {
                listOf(endpoints.apiBaseUrl, endpoints.nextApiBaseUrl).forEach { url ->
                    if (url.isNotBlank() && !isOfficialLainUrl(url)) add(url)
                }
                if (endpoints.imageBaseUrl.isNotBlank() && !isOfficialLainUrl(endpoints.imageBaseUrl)) {
                    add(endpoints.imageBaseUrl)
                }
            }
        } else {
            emptySet()
        }
        lastInsecureOrigins = insecureOrigins
        val http = runtime.httpClient(
            insecureOriginUrls = insecureOrigins,
            followRedirects = false,
            proxyOverride = proxyUrl.takeIf { it.isNotBlank() },
        )
        val gwTransport = when (preset) {
            BangumiSourcePreset.GATEWAY -> BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = endpoints.apiBaseUrl,
                nextBaseUrl = endpoints.nextApiBaseUrl,
                apiKey = builtinGateway.apiKey,
                isBuiltinGateway = true,
            )
            BangumiSourcePreset.CUSTOM_GATEWAY -> BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = endpoints.apiBaseUrl,
                nextBaseUrl = endpoints.nextApiBaseUrl,
                apiKey = customGwKey,
                isBuiltinGateway = false,
            )
            BangumiSourcePreset.OFFICIAL, BangumiSourcePreset.CUSTOM -> null
        }
        val gatewayImageAuth = if (preset == BangumiSourcePreset.CUSTOM_GATEWAY && proxyImages) {
            GatewayImageAuthSpec.fromBaseUrl(endpoints.imageBaseUrl, customGwKey)
        } else {
            null
        }
        // 严禁 CUSTOM_GATEWAY 与 CUSTOM 镜像将请求静默回落至官方 next.bgm.tv/p1
        val allowOfficialNextFallback = preset == BangumiSourcePreset.GATEWAY || preset == BangumiSourcePreset.OFFICIAL
        val catalog = BangumiCatalogApi(
            httpClient = http,
            baseUrl = endpoints.apiBaseUrl,
            gatewayTransport = gwTransport,
            nextApiFallbackBaseUrl = if (allowOfficialNextFallback) OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl else null,
        )
        val commentApi = BangumiCommentApi(
            httpClient = http,
            officialBaseUrl = endpoints.apiBaseUrl,
            nextBaseUrl = endpoints.nextApiBaseUrl,
            gatewayTransport = gwTransport,
            allowNextEpisodesFallback = allowOfficialNextFallback,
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
            gatewayImageAuth = gatewayImageAuth,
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
        val insecure = if (
            active.allowSelfSigned &&
            active.endpoints.imageBaseUrl.isNotBlank() &&
            !isOfficialLainUrl(active.endpoints.imageBaseUrl)
        ) {
            setOf(active.endpoints.imageBaseUrl)
        } else {
            emptySet()
        }
        mutableMediaPolicy.value = BangumiMediaPolicy(
            allowedImageHosts = allowedHosts,
            insecureOrigins = insecure,
            proxyUrl = active.proxyUrl,
            policyVersion = policyVersion.incrementAndGet(),
            gatewayImageAuth = active.gatewayImageAuth,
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
