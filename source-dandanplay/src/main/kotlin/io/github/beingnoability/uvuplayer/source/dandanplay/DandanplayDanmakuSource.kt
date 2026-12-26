package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuFolderBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceError
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.identity.validateSafeRegexPattern
import io.github.beingnoability.uvuplayer.ext.runtime.PREFIX_MD5_16M_CACHE_KEY
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.runtime.computePrefixMd5
import io.github.beingnoability.uvuplayer.ext.runtime.isLoopbackHostLiteral
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching
import io.github.beingnoability.uvuplayer.ext.settings.FieldVisibilityCondition
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SettingChoiceOption
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionErrorKind
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsValidationError
import io.ktor.http.Url

const val DANDANPLAY_SOURCE_ID: String = "dandanplay"
const val DANDANPLAY_DEFAULT_TMDB_PATTERN: String = """tmdb(?:id)?[=-](\d+)"""

private const val KEY_GATEWAY_MODE = "gateway_mode"
private const val KEY_CUSTOM_GATEWAY_URL = "custom_gateway_url"
private const val KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED = "custom_gateway_allow_self_signed_tls"
private const val KEY_GATEWAY_API_KEY = "gateway_api_key"
private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
private const val KEY_ALLOW_SELF_SIGNED = "allow_self_signed_tls"
private const val KEY_APP_ID = "app_id"
private const val KEY_APP_SECRET = "app_secret"
private const val KEY_MATCH_ORDER = "match_order"
private const val KEY_TMDB_PATTERN = "tmdb_id_pattern"

private const val MODE_BUILTIN_PROXY = "BUILTIN_PROXY"
private const val MODE_CUSTOM_GATEWAY = "CUSTOM_GATEWAY"
private const val MODE_OFFICIAL_DIRECT = "OFFICIAL_DIRECT"
private const val MODE_CUSTOM_SERVER = "CUSTOM_SERVER"

private val DEFAULT_MATCH_ORDER = listOf(
    DandanplayMatchMethod.HASH.name,
    DandanplayMatchMethod.TMDB_DATABASE.name,
    DandanplayMatchMethod.BANGUMI_DATABASE.name,
    DandanplayMatchMethod.TMDB_PATH.name,
)

class DandanplayDanmakuSourceFactory : DanmakuSourceFactory {
    override val sourceId: String = DANDANPLAY_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Dandanplay", zh = "弹弹play")
    override val defaultPriority: Int = 10
    override val defaultEnabled: Boolean = true

    override fun create(context: SourceRuntimeContext): DanmakuSource = DandanplayDanmakuSource(context)
}

class DandanplayDanmakuSource internal constructor(
    private val runtime: SourceRuntimeContext,
    private val builtinGateway: DandanBuiltinGatewaySpec,
    private val testConnectionTimeoutMs: Long = DANDANPLAY_TEST_CONNECTION_TIMEOUT_MS,
    private val officialBaseUrl: String = DandanplayApi.OFFICIAL_BASE_URL,
) : DanmakuSource {

    constructor(runtime: SourceRuntimeContext) : this(runtime, defaultDandanBuiltinGatewaySpec())

    override val sourceId: String = DANDANPLAY_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Dandanplay", zh = "弹弹play")
    override val defaultPriority: Int = 10
    override val supportsConnectionTest: Boolean = true

    override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
        usesFingerprint = true,
        sidecarSuffixes = emptyList(),
        externalIdNamespaces = setOf("tmdb", "bangumi"),
        manualMatchMode = DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE,
        supportsFolderPropagation = true,
        supportsOfficialShift = true,
    )

    private val defaultMode: String =
        if (builtinGateway.isConfigured) MODE_BUILTIN_PROXY else MODE_CUSTOM_GATEWAY

    override val settingsSchema: SourceSettingsSchema = buildSettingsSchema()

    private fun buildSettingsSchema(): SourceSettingsSchema {
        val modeOptions = buildList {
            if (builtinGateway.isConfigured) {
                add(SettingChoiceOption(MODE_BUILTIN_PROXY, LocalizedText("Built-in Gateway (Recommended)", "内置网关（推荐）")))
            }
            add(SettingChoiceOption(MODE_CUSTOM_GATEWAY, LocalizedText("Custom cfdanban Gateway", "自建 cfdanban 网关")))
            add(SettingChoiceOption(MODE_OFFICIAL_DIRECT, LocalizedText("Official Direct (AppId)", "官方直连（自备 AppId）")))
            add(SettingChoiceOption(MODE_CUSTOM_SERVER, LocalizedText("Custom Server", "自定义弹弹play服务器")))
        }
        val modeDescription = if (builtinGateway.isConfigured) {
            LocalizedText(
                "Built-in gateway works out of the box without an AppId; switch anytime to self-hosted cfdanban or official direct.",
                "内置网关无需填写 AppId 即可开箱使用；也可切换为自建 cfdanban 网关、官方直连或自定义服务器。",
            )
        } else {
            LocalizedText(
                "Configure a self-hosted cfdanban gateway, official DanDanPlay AppId, or custom server.",
                "请配置自建 cfdanban 网关地址与密钥，或切换官方直连（自备 AppId）/ 自定义服务器。",
            )
        }
        return SourceSettingsSchema(
            fields = listOf(
                SourceSettingField.SingleChoice(
                    key = KEY_GATEWAY_MODE,
                    label = LocalizedText("Server Mode", "服务器模式"),
                    description = modeDescription,
                    options = modeOptions,
                    defaultValue = defaultMode,
                ),
                SourceSettingField.HttpsEndpoint(
                    key = KEY_CUSTOM_GATEWAY_URL,
                    label = LocalizedText("Gateway URL", "网关地址"),
                    description = LocalizedText(
                        "Single-domain path prefix (e.g. https://api.example.com/dandan) or dedicated subdomain (https://dandan.example.com).",
                        "支持单域名路径前缀（如 https://api.example.com/dandan）或独立子域名（https://dandan.example.com）。",
                    ),
                    defaultUrl = "",
                    placeholder = LocalizedText("https://api.example.com/dandan", "https://api.example.com/dandan"),
                    allowSelfSignedToggleKey = KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED,
                    allowSelfSignedLabel = LocalizedText(
                        "Allow self-signed HTTPS certificate for this gateway",
                        "允许此自建网关使用自签 HTTPS 证书",
                    ),
                    allowSelfSignedDefault = false,
                    visibleWhen = FieldVisibilityCondition(KEY_GATEWAY_MODE, setOf(MODE_CUSTOM_GATEWAY)),
                ),
                SourceSettingField.Secret(
                    key = KEY_GATEWAY_API_KEY,
                    label = LocalizedText("Gateway API Key", "网关 API Key"),
                    description = LocalizedText(
                        "Sent as Authorization: Bearer <key> and stored encrypted in device keystore.",
                        "以 Authorization: Bearer 方式鉴权，并使用系统密钥库加密存储。",
                    ),
                    placeholder = LocalizedText("Enter cfdanban Gateway Key", "输入 cfdanban 网关密钥"),
                    visibleWhen = FieldVisibilityCondition(KEY_GATEWAY_MODE, setOf(MODE_CUSTOM_GATEWAY)),
                ),
                SourceSettingField.HttpsEndpoint(
                    key = KEY_CUSTOM_BASE_URL,
                    label = LocalizedText("Custom Server URL", "自定义服务器地址"),
                    description = LocalizedText(
                        "Used only in Custom Server mode (https:// required except loopback).",
                        "仅在「自定义弹弹play服务器」模式下生效（除本机回环外强制 https://）。",
                    ),
                    defaultUrl = "",
                    placeholder = LocalizedText("https://danmaku.example.com", "https://danmaku.example.com"),
                    allowSelfSignedToggleKey = KEY_ALLOW_SELF_SIGNED,
                    allowSelfSignedLabel = LocalizedText(
                        "Allow self-signed HTTPS certificate for this server",
                        "允许此自定义服务器使用自签 HTTPS 证书",
                    ),
                    allowSelfSignedDefault = false,
                    visibleWhen = FieldVisibilityCondition(KEY_GATEWAY_MODE, setOf(MODE_CUSTOM_SERVER)),
                ),
                SourceSettingField.Text(
                    key = KEY_APP_ID,
                    label = LocalizedText("AppId", "AppId"),
                    description = LocalizedText(
                        "Required for Official Direct; optional for Custom Server (leave both blank for unauthenticated servers).",
                        "官方直连必填；自定义服务器可选（AppId 与 AppSecret 均留空则免签直发）。",
                    ),
                    placeholder = LocalizedText("Enter AppId", "输入 AppId"),
                    visibleWhen = FieldVisibilityCondition(KEY_GATEWAY_MODE, setOf(MODE_OFFICIAL_DIRECT, MODE_CUSTOM_SERVER)),
                ),
                SourceSettingField.Secret(
                    key = KEY_APP_SECRET,
                    label = LocalizedText("AppSecret", "AppSecret"),
                    description = LocalizedText(
                        "Stored encrypted in device keystore.",
                        "使用系统密钥库加密存储。",
                    ),
                    placeholder = LocalizedText("Enter AppSecret", "输入 AppSecret"),
                    visibleWhen = FieldVisibilityCondition(KEY_GATEWAY_MODE, setOf(MODE_OFFICIAL_DIRECT, MODE_CUSTOM_SERVER)),
                ),
                SourceSettingField.ReorderableSet(
                    key = KEY_MATCH_ORDER,
                    label = LocalizedText("Match Priority Order", "自动匹配优先级"),
                    options = listOf(
                        SettingChoiceOption(DandanplayMatchMethod.HASH.name, LocalizedText("File 16 MiB MD5 Fingerprint", "文件前 16 MiB 哈希指纹")),
                        SettingChoiceOption(DandanplayMatchMethod.TMDB_DATABASE.name, LocalizedText("External TMDB ID", "外部 TMDB ID")),
                        SettingChoiceOption(DandanplayMatchMethod.BANGUMI_DATABASE.name, LocalizedText("External Bangumi ID", "外部 Bangumi ID")),
                        SettingChoiceOption(DandanplayMatchMethod.TMDB_PATH.name, LocalizedText("Path TMDB Regex", "路径正则提取 TMDB ID")),
                    ),
                    defaultOrder = DEFAULT_MATCH_ORDER,
                    advanced = true,
                ),
                SourceSettingField.Text(
                    key = KEY_TMDB_PATTERN,
                    label = LocalizedText("Path TMDB Regex", "路径 TMDB ID 提取正则"),
                    defaultValue = DANDANPLAY_DEFAULT_TMDB_PATTERN,
                    placeholder = LocalizedText(DANDANPLAY_DEFAULT_TMDB_PATTERN, DANDANPLAY_DEFAULT_TMDB_PATTERN),
                    advanced = true,
                ),
            ),
        )
    }

    private data class EffectiveConfig(
        val mode: String,
        val customGatewayUrl: String,
        val customGatewayAllowSelfSigned: Boolean,
        val customGatewayApiKey: String,
        val customBaseUrl: String,
        val allowSelfSigned: Boolean,
        val appId: String,
        val appSecret: String,
        val matchOrder: List<DandanplayMatchMethod>,
        val tmdbPattern: String,
    )

    @Volatile
    private var config: EffectiveConfig = EffectiveConfig(
        mode = defaultMode,
        customGatewayUrl = "",
        customGatewayAllowSelfSigned = false,
        customGatewayApiKey = "",
        customBaseUrl = "",
        allowSelfSigned = false,
        appId = "",
        appSecret = "",
        matchOrder = parseDandanplayMatchOrder(DEFAULT_MATCH_ORDER),
        tmdbPattern = DANDANPLAY_DEFAULT_TMDB_PATTERN,
    )

    @Volatile
    private var lastInsecureOrigin: String? = null

    @Volatile
    private var lastObservedProxyUrl: String = runtime.sharedProxyUrlFlow.value

    override val isConfigured: Boolean
        get() = when (config.mode) {
            MODE_BUILTIN_PROXY -> builtinGateway.isConfigured
            MODE_CUSTOM_GATEWAY -> validateEndpointUrl(config.customGatewayUrl) == null &&
                validateGatewayApiKey(config.customGatewayApiKey) == null
            MODE_OFFICIAL_DIRECT -> config.appId.isNotBlank() && config.appSecret.isNotBlank()
            MODE_CUSTOM_SERVER -> validateEndpointUrl(config.customBaseUrl) == null &&
                (config.appId.isBlank() == config.appSecret.isBlank())
            else -> false
        }

    override suspend fun onSettingsChanged(values: Map<String, String>, secrets: Map<String, String>) {
        val prevInsecure = lastInsecureOrigin
        applyConfig(values, secrets)
        DandanplaySourceCircuitGate.resetAll()
        if (!prevInsecure.isNullOrBlank() && prevInsecure != lastInsecureOrigin) {
            runtime.evictInsecureOrigin(prevInsecure)
        }
    }

    override suspend fun resetTransientHealth() {
        DandanplaySourceCircuitGate.resetAll()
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
        val appId = values[KEY_APP_ID].orEmpty().trim()
        val appSecret = secrets[KEY_APP_SECRET].orEmpty().trim()
        val rawMode = values[KEY_GATEWAY_MODE].orEmpty().ifBlank { defaultMode }
        val mode = resolveEffectiveMode(rawMode, appId, appSecret)
        val activeInsecure = setOfNotNull(lastInsecureOrigin)
        val spec = when (mode) {
            MODE_BUILTIN_PROXY -> {
                if (!builtinGateway.isConfigured) {
                    return SourceConnectionTestResult.Failure(
                        message = LocalizedText(
                            en = "Built-in gateway is not configured in this build.",
                            zh = "当前构建未配置内置网关。",
                        ),
                        kind = SourceConnectionErrorKind.INVALID_CONFIG,
                    )
                }
                DandanplayConnectionProbeSpec(
                    isGatewayMode = true,
                    baseUrl = builtinGateway.normalizedBaseUrl,
                    bearerKey = builtinGateway.apiKey,
                    activeInsecureOrigins = activeInsecure,
                )
            }
            MODE_CUSTOM_GATEWAY -> {
                val gwUrl = normalizeDandanBaseUrl(values[KEY_CUSTOM_GATEWAY_URL].orEmpty())
                val gwKey = secrets[KEY_GATEWAY_API_KEY].orEmpty().trim()
                val allowSelfSigned = values[KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
                DandanplayConnectionProbeSpec(
                    isGatewayMode = true,
                    baseUrl = gwUrl,
                    bearerKey = gwKey,
                    draftInsecureOrigins = if (allowSelfSigned && gwUrl.isNotBlank()) setOf(gwUrl) else emptySet(),
                    activeInsecureOrigins = activeInsecure,
                )
            }
            MODE_OFFICIAL_DIRECT -> {
                if (appId.isBlank() || appSecret.isBlank()) {
                    return SourceConnectionTestResult.Failure(
                        message = LocalizedText(
                            en = "AppId and AppSecret are required for Official Direct mode.",
                            zh = "官方直连模式需要填写 AppId 与 AppSecret。",
                        ),
                        kind = SourceConnectionErrorKind.INVALID_CONFIG,
                    )
                }
                DandanplayConnectionProbeSpec(
                    isGatewayMode = false,
                    baseUrl = officialBaseUrl,
                    appId = appId,
                    appSecret = appSecret,
                    activeInsecureOrigins = activeInsecure,
                )
            }
            else -> {
                val customUrl = normalizeDandanBaseUrl(values[KEY_CUSTOM_BASE_URL].orEmpty())
                val allowSelfSigned = values[KEY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
                DandanplayConnectionProbeSpec(
                    isGatewayMode = false,
                    baseUrl = customUrl,
                    appId = appId,
                    appSecret = appSecret,
                    draftInsecureOrigins = if (allowSelfSigned && customUrl.isNotBlank()) setOf(customUrl) else emptySet(),
                    activeInsecureOrigins = activeInsecure,
                )
            }
        }
        return DandanplayConnectionTester.test(runtime, spec, timeoutMs = testConnectionTimeoutMs)
    }

    override fun validateSettings(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): List<SourceSettingsValidationError> {
        val errors = mutableListOf<SourceSettingsValidationError>()
        val rawMode = values[KEY_GATEWAY_MODE].orEmpty().ifBlank { defaultMode }
        val appId = values[KEY_APP_ID].orEmpty().trim()
        val appSecret = secrets[KEY_APP_SECRET].orEmpty().trim()
        val mode = resolveEffectiveMode(rawMode, appId, appSecret)
        when (mode) {
            MODE_CUSTOM_GATEWAY -> {
                val gwUrl = normalizeDandanBaseUrl(values[KEY_CUSTOM_GATEWAY_URL].orEmpty())
                validateEndpointUrl(gwUrl)?.let { err ->
                    errors += SourceSettingsValidationError(KEY_CUSTOM_GATEWAY_URL, err)
                }
                val gwKey = secrets[KEY_GATEWAY_API_KEY].orEmpty().trim()
                validateGatewayApiKey(gwKey)?.let { err ->
                    errors += SourceSettingsValidationError(KEY_GATEWAY_API_KEY, err)
                }
            }
            MODE_CUSTOM_SERVER -> {
                val url = normalizeDandanBaseUrl(values[KEY_CUSTOM_BASE_URL].orEmpty())
                validateEndpointUrl(url)?.let { err ->
                    errors += SourceSettingsValidationError(KEY_CUSTOM_BASE_URL, err)
                }
                validateCredentialPair(appId, appSecret, errors)
            }
            MODE_OFFICIAL_DIRECT -> {
                validateCredentialPair(appId, appSecret, errors)
            }
        }
        val tmdbPattern = values[KEY_TMDB_PATTERN].orEmpty().ifBlank { DANDANPLAY_DEFAULT_TMDB_PATTERN }
        if (tmdbPattern.length > DandanplayMatcher.TMDB_PATTERN_MAX_LENGTH ||
            validateSafeRegexPattern(tmdbPattern, DandanplayMatcher.TMDB_PATTERN_MAX_LENGTH) != null
        ) {
            errors += SourceSettingsValidationError(
                KEY_TMDB_PATTERN,
                LocalizedText(
                    "Invalid regex or exceeds ${DandanplayMatcher.TMDB_PATTERN_MAX_LENGTH} chars.",
                    "正则表达式无效或超过 ${DandanplayMatcher.TMDB_PATTERN_MAX_LENGTH} 字符上限。",
                ),
            )
        }
        return errors
    }

    private fun validateCredentialPair(
        appId: String,
        appSecret: String,
        errors: MutableList<SourceSettingsValidationError>,
    ) {
        if (appId.isNotBlank() && appSecret.isBlank()) {
            errors += SourceSettingsValidationError(
                KEY_APP_SECRET,
                LocalizedText("AppSecret is required when AppId is set.", "填写 AppId 时必须同时填写 AppSecret。"),
            )
        } else if (appId.isBlank() && appSecret.isNotBlank()) {
            errors += SourceSettingsValidationError(
                KEY_APP_ID,
                LocalizedText("AppId is required when AppSecret is set.", "填写 AppSecret 时必须同时填写 AppId。"),
            )
        }
    }

    private fun resolveEffectiveMode(rawMode: String, appId: String, appSecret: String): String {
        val candidate = when (rawMode) {
            MODE_BUILTIN_PROXY, MODE_CUSTOM_GATEWAY, MODE_OFFICIAL_DIRECT, MODE_CUSTOM_SERVER -> rawMode
            else -> defaultMode
        }
        if (candidate == MODE_BUILTIN_PROXY && !builtinGateway.isConfigured) {
            return if (appId.isNotBlank() && appSecret.isNotBlank()) MODE_OFFICIAL_DIRECT else MODE_CUSTOM_GATEWAY
        }
        return candidate
    }

    private fun applyConfig(values: Map<String, String>, secrets: Map<String, String>) {
        val appId = values[KEY_APP_ID].orEmpty().trim()
        val appSecret = secrets[KEY_APP_SECRET].orEmpty().trim()
        val rawMode = values[KEY_GATEWAY_MODE].orEmpty().ifBlank { defaultMode }
        val mode = resolveEffectiveMode(rawMode, appId, appSecret)
        val customGatewayUrl = normalizeDandanBaseUrl(values[KEY_CUSTOM_GATEWAY_URL].orEmpty())
        val customGatewayAllowSelfSigned = values[KEY_CUSTOM_GATEWAY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
        val customGatewayApiKey = secrets[KEY_GATEWAY_API_KEY].orEmpty().trim()
        val customUrl = normalizeDandanBaseUrl(values[KEY_CUSTOM_BASE_URL].orEmpty())
        val allowSelfSigned = values[KEY_ALLOW_SELF_SIGNED]?.toBooleanStrictOrNull() == true
        val rawOrder = values[KEY_MATCH_ORDER].orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val order = parseDandanplayMatchOrder(rawOrder.ifEmpty { DEFAULT_MATCH_ORDER })
            .ifEmpty { parseDandanplayMatchOrder(DEFAULT_MATCH_ORDER) }
        val pattern = values[KEY_TMDB_PATTERN].orEmpty().trim()
            .takeIf { it.isNotEmpty() && DandanplayMatcher.isValidTmdbMatchPattern(it) }
            ?: DANDANPLAY_DEFAULT_TMDB_PATTERN
        config = EffectiveConfig(
            mode = mode,
            customGatewayUrl = customGatewayUrl,
            customGatewayAllowSelfSigned = customGatewayAllowSelfSigned,
            customGatewayApiKey = customGatewayApiKey,
            customBaseUrl = customUrl,
            allowSelfSigned = allowSelfSigned,
            appId = appId,
            appSecret = appSecret,
            matchOrder = order,
            tmdbPattern = pattern,
        )
        lastInsecureOrigin = when {
            mode == MODE_CUSTOM_GATEWAY && customGatewayAllowSelfSigned && customGatewayUrl.isNotBlank() -> customGatewayUrl
            mode == MODE_CUSTOM_SERVER && allowSelfSigned && customUrl.isNotBlank() -> customUrl
            else -> null
        }
    }

    private suspend fun syncProxyChangeHealthReset() {
        val currentProxy = runtime.sharedProxyUrlFlow.value
        if (currentProxy != lastObservedProxyUrl) {
            lastObservedProxyUrl = currentProxy
            DandanplaySourceCircuitGate.resetAll()
        }
    }

    private fun canFallbackToOfficial(cfg: EffectiveConfig): Boolean =
        cfg.mode == MODE_BUILTIN_PROXY && cfg.appId.isNotBlank() && cfg.appSecret.isNotBlank()

    private fun isGatewayFailoverError(err: Throwable?): Boolean = when (err) {
        null -> false
        is DandanplayResponseTooLargeException -> false
        is DandanplayTimeoutException, is DandanplayCircuitOpenException -> true
        is DandanplayHttpException -> err.statusCode >= 500 || err.statusCode == 429 || err.statusCode == 401
        is kotlinx.serialization.SerializationException -> false
        else -> true
    }

    private fun createApiAndMatcher(forceOfficialDirect: Boolean = false): Pair<DandanplayApi, DandanplayMatcher> {
        val cfg = config
        val baseUrl: String
        val proxyApiKey: String?
        val insecureOrigins: Set<String>
        when {
            forceOfficialDirect || cfg.mode == MODE_OFFICIAL_DIRECT -> {
                baseUrl = DandanplayApi.OFFICIAL_BASE_URL
                proxyApiKey = null
                insecureOrigins = emptySet()
            }
            cfg.mode == MODE_CUSTOM_GATEWAY -> {
                baseUrl = cfg.customGatewayUrl
                proxyApiKey = cfg.customGatewayApiKey
                insecureOrigins = if (cfg.customGatewayAllowSelfSigned && cfg.customGatewayUrl.isNotBlank()) {
                    setOf(cfg.customGatewayUrl)
                } else {
                    emptySet()
                }
            }
            cfg.mode == MODE_CUSTOM_SERVER -> {
                baseUrl = cfg.customBaseUrl.ifBlank { DandanplayApi.OFFICIAL_BASE_URL }
                proxyApiKey = null
                insecureOrigins = if (cfg.allowSelfSigned && cfg.customBaseUrl.isNotBlank()) {
                    setOf(cfg.customBaseUrl)
                } else {
                    emptySet()
                }
            }
            else -> {
                baseUrl = builtinGateway.normalizedBaseUrl
                proxyApiKey = builtinGateway.apiKey
                insecureOrigins = emptySet()
            }
        }
        val http = runtime.httpClient(
            insecureOriginUrls = insecureOrigins,
            followRedirects = false,
            proxyOverride = runtime.sharedProxyUrlFlow.value.takeIf { it.isNotBlank() },
        )
        val api = DandanplayApi(
            httpClient = http,
            appId = cfg.appId,
            appSecret = cfg.appSecret,
            baseUrl = baseUrl,
            proxyApiKey = proxyApiKey,
        )
        val fetcher = DandanplayCommentFetcher(api)
        return api to DandanplayMatcher(api, fetcher)
    }

    private suspend fun <T> runWithOptionalOfficialFallback(
        block: suspend (DandanplayApi, DandanplayMatcher) -> T,
    ): Result<T> {
        syncProxyChangeHealthReset()
        val cfg = config
        val (primaryApi, primaryMatcher) = createApiAndMatcher(forceOfficialDirect = false)
        val primaryAttempt = runSourceCatching { block(primaryApi, primaryMatcher) }
        val primaryErr = primaryAttempt.exceptionOrNull()
        if (cfg.mode == MODE_BUILTIN_PROXY &&
            primaryErr is DandanplayHttpException &&
            primaryErr.statusCode == 401
        ) {
            DandanplaySourceCircuitGate.openCircuitForAuthRevoked(builtinGateway.normalizedBaseUrl)
        }
        if (primaryAttempt.isSuccess || !canFallbackToOfficial(cfg) || !isGatewayFailoverError(primaryErr)) {
            return primaryAttempt
        }
        val (officialApi, officialMatcher) = createApiAndMatcher(forceOfficialDirect = true)
        return runSourceCatching { block(officialApi, officialMatcher) }
    }

    override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome {
        if (!isConfigured) return DanmakuMatchOutcome()
        val cfg = config
        val databaseTmdbId = context.externalIds["tmdb"]?.toLongOrNull()?.takeIf { it > 0L }
        val databaseBangumiId = context.externalIds["bangumi"]?.toLongOrNull()?.takeIf { it > 0L }
        val hashProvider: suspend () -> Pair<Long, String>? = {
            val fp = context.getOrComputeFingerprint(PREFIX_MD5_16M_CACHE_KEY) { streamer ->
                computePrefixMd5(streamer)
            }
            val size = fp?.totalSizeBytes ?: context.fileSizeBytes
            if (fp != null && size != null && size > 0L && fp.value.isNotBlank()) {
                size to fp.value
            } else {
                null
            }
        }
        val attempt = runWithOptionalOfficialFallback { _, matcher ->
            matcher.match(
                DandanplayMatchQuery(
                    fileName = context.fileName,
                    urlOrPath = context.logicalPath.ifBlank { context.fileName },
                    config = DandanplayMatchConfig(
                        tmdbIdMatchPattern = cfg.tmdbPattern,
                        matchOrder = cfg.matchOrder,
                    ),
                    hashProvider = hashProvider,
                    databaseTmdbId = databaseTmdbId,
                    seasonHint = context.seasonHint,
                    episodeHint = context.episodeHint,
                    episodeOrdinalHint = context.episodeOrdinalHint,
                    bangumiEpisodeOffset = context.episodeOffsetHint,
                    databaseBangumiSubjectId = databaseBangumiId,
                    seriesTitleHint = context.seriesTitleHint,
                    signals = context.signals,
                ),
            )
        }
        val err = attempt.exceptionOrNull()?.let(::classifyError)
        val res = attempt.getOrNull() ?: return DanmakuMatchOutcome(hit = null, error = err)
        if (res.ambiguous || res.episodeId <= 0L) {
            val suggested = res.candidateAnimes
                .ifEmpty {
                    listOfNotNull(
                        res.animeId.takeIf { it > 0L }?.let {
                            DandanplayAnimeSummary(animeId = it, animeTitle = res.animeTitle)
                        },
                    )
                }
                .map { cand ->
                    DanmakuSeriesCandidate(
                        seriesId = cand.animeId.toString(),
                        title = cand.animeTitle,
                        typeLabel = cand.typeDescription?.takeIf { it.isNotBlank() } ?: cand.type,
                    )
                }
            return DanmakuMatchOutcome(
                hit = null,
                error = null,
                suggestedCandidates = suggested,
                lowConfidenceSkipped = true,
            )
        }
        return DanmakuMatchOutcome(hit = res.toHit(), error = null)
    }

    override suspend fun matchFromFolderBinding(
        binding: DanmakuFolderBinding,
        context: DanmakuMatchContext,
    ): DanmakuMatchOutcome {
        if (!isConfigured || binding.sourceId != sourceId) return DanmakuMatchOutcome()
        val animeId = binding.seriesId.toLongOrNull()?.takeIf { it > 0L } ?: return DanmakuMatchOutcome()
        val bgmRes = runWithOptionalOfficialFallback { api, matcher ->
            val bgm = api.bangumi(animeId).bangumi ?: return@runWithOptionalOfficialFallback null
            bgm to matcher
        }
        val (bgm, matcher) = bgmRes.getOrNull()
            ?: return DanmakuMatchOutcome(error = bgmRes.exceptionOrNull()?.let(::classifyError))
        val sig = context.signals
        val located = matcher.locateEpisode(
            episodes = bgm.episodes,
            locate = EpisodeLocateContext(
                fileName = context.fileName,
                episodeHint = context.episodeHint,
                bangumiEpisodeOffset = binding.episodeOffset.toLong(),
                allowFileNameFallback = binding.episodeOffset == 0,
                siblingMinEpisode = sig.siblingMinEpisode,
                isSpecial = sig.isSpecial,
                specialIndex = sig.specialIndex,
                episodeDecimalHint = sig.episodeDecimalHint,
                strictOffset = binding.episodeOffset != 0,
            ),
        ) ?: return DanmakuMatchOutcome()
        val originKind = if (binding.manual) MatchOriginKind.MANUAL else MatchOriginKind.FOLDER_CACHE
        return DanmakuMatchOutcome(
            hit = DanmakuMatchHit(
                sourceId = sourceId,
                itemId = located.episodeId.toString(),
                seriesId = bgm.animeId.toString(),
                seriesTitle = bgm.animeTitle,
                itemTitle = located.episodeTitle,
                shiftSec = 0,
                origin = DanmakuMatchOrigin(originKind),
                publishedHints = buildPublishedHints(bgm.animeTitle, bgm.bangumiUrl),
            ),
        )
    }

    override suspend fun matchFromHints(context: DanmakuMatchContext): DanmakuMatchOutcome {
        if (!isConfigured) return DanmakuMatchOutcome()
        val bgmSubjectId = context.externalHints[StandardHintKeys.externalId("bangumi")]
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
        val hintTitle = context.externalHints[StandardHintKeys.SERIES_TITLE]?.takeIf { it.isNotBlank() }
        if (bgmSubjectId == null && hintTitle == null) return DanmakuMatchOutcome()
        val sig = context.signals
        val attempt = runWithOptionalOfficialFallback { _, matcher ->
            val bySubject = bgmSubjectId?.let { subjectId ->
                matcher.matchByBangumiSubject(
                    subjectId = subjectId,
                    locate = EpisodeLocateContext(
                        fileName = context.fileName,
                        episodeHint = context.episodeHint,
                        bangumiEpisodeOffset = context.episodeOffsetHint,
                        isSpecial = sig.isSpecial,
                        specialIndex = sig.specialIndex,
                        episodeDecimalHint = sig.episodeDecimalHint,
                    ),
                    seriesTitleHint = hintTitle,
                    season = context.seasonHint,
                )
            }
            bySubject ?: hintTitle?.let { officialTitle ->
                matcher.matchByFileName(
                    DandanplayMatchQuery(
                        fileName = context.fileName,
                        seasonHint = context.seasonHint,
                        episodeHint = context.episodeHint,
                        bangumiEpisodeOffset = context.episodeOffsetHint,
                        seriesTitleHint = officialTitle,
                        signals = sig,
                    ),
                )
            }
        }
        val err = attempt.exceptionOrNull()?.let(::classifyError)
        val res = attempt.getOrNull() ?: return DanmakuMatchOutcome(error = err)
        return DanmakuMatchOutcome(
            hit = res.toHit().copy(origin = DanmakuMatchOrigin(MatchOriginKind.HINT_RESCUE)),
        )
    }

    override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
        if (!isConfigured) return Result.success(emptyList())
        val numericId = itemId.toLongOrNull()?.takeIf { it > 0L } ?: return Result.success(emptyList())
        return runWithOptionalOfficialFallback { api, _ -> DandanplayCommentFetcher(api).fetchOrThrow(numericId) }
    }

    override suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>> {
        if (!isConfigured) return Result.success(emptyList())
        return runWithOptionalOfficialFallback { api, _ ->
            api.searchAnime(keyword).animes.map { anime ->
                DanmakuSeriesCandidate(
                    seriesId = anime.animeId.toString(),
                    title = anime.animeTitle,
                    typeLabel = anime.typeDescription?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    override suspend fun listSeriesItems(seriesId: String): Result<List<DanmakuItemCandidate>> {
        if (!isConfigured) return Result.success(emptyList())
        val numericId = seriesId.toLongOrNull()?.takeIf { it > 0L } ?: return Result.success(emptyList())
        return runWithOptionalOfficialFallback { api, _ ->
            val bgm = api.bangumi(numericId).bangumi
            val seriesTitle = bgm?.animeTitle.orEmpty()
            bgm?.episodes.orEmpty().map { ep ->
                DanmakuItemCandidate(
                    itemId = ep.episodeId.toString(),
                    seriesId = seriesId,
                    seriesTitle = seriesTitle,
                    title = ep.episodeTitle,
                    episodeNumber = ep.episodeNumber?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    override suspend fun resolveAdditionalHints(hit: DanmakuMatchHit): Map<String, String> {
        if (!isConfigured) return emptyMap()
        val numericId = hit.seriesId?.toLongOrNull()?.takeIf { it > 0L } ?: return emptyMap()
        val bgm = runWithOptionalOfficialFallback { api, _ -> api.bangumi(numericId).bangumi }.getOrNull() ?: return emptyMap()
        return buildPublishedHints(bgm.animeTitle, bgm.bangumiUrl)
    }

    override fun classifyError(t: Throwable?): DanmakuSourceError? {
        if (t == null) return null
        return when (t) {
            is DandanplayHttpException -> when (t.statusCode) {
                429 -> DanmakuSourceError.RateLimited(t.retryAfterSeconds)
                401, 403 -> DanmakuSourceError.AuthFailed("HTTP ${t.statusCode}")
                else -> DanmakuSourceError.Network("HTTP ${t.statusCode}")
            }
            is DandanplayTimeoutException -> DanmakuSourceError.Network("Request timed out")
            is DandanplayCircuitOpenException -> DanmakuSourceError.Network("Service temporarily unavailable")
            is DandanplayResponseTooLargeException -> DanmakuSourceError.Network("Response too large")
            else -> DanmakuSourceError.Network(t.message ?: "Network error")
        }
    }

    private fun DandanplayMatchResult.toHit(): DanmakuMatchHit = DanmakuMatchHit(
        sourceId = sourceId,
        itemId = episodeId.toString(),
        seriesId = animeId.takeIf { it > 0L }?.toString(),
        seriesTitle = animeTitle,
        itemTitle = episodeTitle,
        shiftSec = shift,
        origin = DanmakuMatchOrigin(matchMethod.toOriginKind(), detailLabel = matchMethod.name),
        ambiguous = ambiguous,
        confidence = if (ambiguous) MatchConfidence.LOW else MatchConfidence.HIGH,
        publishedHints = if (ambiguous) {
            emptyMap()
        } else {
            buildMap {
                if (animeTitle.isNotBlank()) put(StandardHintKeys.SERIES_TITLE, animeTitle)
            }
        },
    )

    private fun buildPublishedHints(seriesTitle: String?, bangumiUrl: String?): Map<String, String> = buildMap {
        seriesTitle?.takeIf { it.isNotBlank() }?.let { put(StandardHintKeys.SERIES_TITLE, it) }
        bangumiUrl?.takeIf { it.isNotBlank() }?.let { url ->
            put(StandardHintKeys.externalUrl("bangumi"), url)
            BANGUMI_URL_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.let { id ->
                put(StandardHintKeys.externalId("bangumi"), id)
            }
        }
    }

    companion object {
        private val BANGUMI_URL_ID_REGEX = Regex("""(?i)(?:bgm\.tv|bangumi\.tv|chii\.in)/subject/(\d+)""")

        internal fun validateEndpointUrl(raw: String): LocalizedText? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return LocalizedText("Server URL cannot be empty.", "服务器地址不能为空。")
            val parsed = runCatching { Url(trimmed) }.getOrNull()
                ?: return LocalizedText("Invalid URL format.", "地址格式无效。")
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "https" && !(scheme == "http" && isLoopbackHostLiteral(parsed.host))) {
                return LocalizedText("HTTPS is required (HTTP allowed only for loopback).", "必须使用 https://（仅本机回环允许明文 http://）。")
            }
            if (parsed.host.isBlank()) return LocalizedText("Missing host.", "缺少主机名。")
            if (parsed.user != null || parsed.password != null) {
                return LocalizedText("Credentials in URL are not allowed.", "地址中不能包含 user:password@。")
            }
            return null
        }

        internal fun validateGatewayApiKey(raw: String): LocalizedText? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return LocalizedText("Gateway API Key is required.", "必须填写网关 API Key。")
            }
            if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_GATEWAY_API_KEY_BYTES) {
                return LocalizedText(
                    "Gateway API Key must not exceed $MAX_GATEWAY_API_KEY_BYTES bytes.",
                    "网关 API Key 长度不能超过 $MAX_GATEWAY_API_KEY_BYTES 字节。",
                )
            }
            return null
        }
    }
}
