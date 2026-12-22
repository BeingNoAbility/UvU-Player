package io.github.beingnoability.uvuplayer.plugin

import io.github.beingnoability.uvuplayer.bangumi.BangumiEndpointConfig
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.parseHttpsBaseUrl
import io.github.beingnoability.uvuplayer.bangumi.resolveBangumiEndpoints
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.parseDanmakuMatchOrder
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.PREFIX_HASH_MAX_BYTES
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

val DEFAULT_DANMAKU_MATCH_PRIORITY: List<String> = listOf(
    DanmakuMatchMethod.TMDB_DATABASE.name,
    DanmakuMatchMethod.TMDB_PATH.name,
    DanmakuMatchMethod.HASH.name,
)

private val KNOWN_DANMAKU_MATCH_METHODS = listOf(
    DanmakuMatchMethod.TMDB_DATABASE.name,
    DanmakuMatchMethod.TMDB_PATH.name,
    DanmakuMatchMethod.HASH.name,
)

data class BangumiPluginSourceSettings(
    val preset: BangumiSourcePreset = BangumiSourcePreset.GATEWAY,
    val customSiteBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.siteBaseUrl,
    val customApiBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
    val customNextApiBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
    val customImageBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
    val thirdPartyDisclaimerAcceptedFor: String = "",
    /** 仅对自定义 HTTPS 镜像端点 `(host, port)` 生效的自签证书放行（官方与内置网关始终严格 CA 校验）。 */
    val allowInsecureTls: Boolean = false,
) {
    fun normalizedForUse(): BangumiPluginSourceSettings {
        val safePreset = when (preset) {
            BangumiSourcePreset.GATEWAY -> BangumiSourcePreset.GATEWAY
            BangumiSourcePreset.OFFICIAL -> BangumiSourcePreset.OFFICIAL
            BangumiSourcePreset.CUSTOM -> {
                val allValid = listOf(
                    customSiteBaseUrl,
                    customApiBaseUrl,
                    customNextApiBaseUrl,
                    customImageBaseUrl,
                ).all { parseHttpsBaseUrl(it).isValid }
                if (allValid && customIdentity() == thirdPartyDisclaimerAcceptedFor) {
                    BangumiSourcePreset.CUSTOM
                } else {
                    BangumiSourcePreset.OFFICIAL
                }
            }
        }
        return copy(preset = safePreset)
    }

    fun customIdentity(): String = listOf(
        customSiteBaseUrl.trim().trimEnd('/'),
        customApiBaseUrl.trim().trimEnd('/'),
        customNextApiBaseUrl.trim().trimEnd('/'),
        customImageBaseUrl.trim().trimEnd('/'),
    ).joinToString("|")

    fun endpoints(): BangumiEndpointConfig {
        val safe = normalizedForUse()
        return resolveBangumiEndpoints(
            preset = safe.preset,
            customSiteBaseUrl = safe.customSiteBaseUrl,
            customApiBaseUrl = safe.customApiBaseUrl,
            customNextApiBaseUrl = safe.customNextApiBaseUrl,
            customImageBaseUrl = safe.customImageBaseUrl,
        )
    }

    /** 返回允许自签 HTTPS 的自定义镜像源 URL 集合；官方与内置网关恒返回空集合（严格 CA）。 */
    fun insecureOriginUrls(): Set<String> {
        val safe = normalizedForUse()
        if (safe.preset != BangumiSourcePreset.CUSTOM || !safe.allowInsecureTls) return emptySet()
        return setOf(
            safe.customSiteBaseUrl,
            safe.customApiBaseUrl,
            safe.customNextApiBaseUrl,
            safe.customImageBaseUrl,
        )
    }
}

data class AnimePluginSettings(
    val danmakuFeatureEnabled: Boolean = true,
    val bangumiCommentsFeatureEnabled: Boolean = true,
    val portraitCommentsDefaultExpanded: Boolean = true,
    val bangumiDataSource: BangumiPluginSourceSettings = BangumiPluginSourceSettings(),
    val dandanplayUseProxy: Boolean = true,
    val dandanplayAppId: String = "",
    val dandanplayAppSecret: String = "",
    val dandanplayBaseUrl: String = DEFAULT_DANDANPLAY_BASE_URL,
    /** 仅对非官方自定义 HTTPS 弹弹play API 端点 `(host, port)` 生效的自签证书放行。 */
    val dandanplayAllowInsecureTls: Boolean = false,
    val networkProxyUrl: String = "",
    val tmdbIdMatchPattern: String = DEFAULT_TMDB_MATCH_PATTERN,
    val danmakuMatchPriority: List<String> = DEFAULT_DANMAKU_MATCH_PRIORITY,
    val danmakuEnabled: Boolean = true,
    val danmakuShowMatchToast: Boolean = false,
    val danmakuAutoManualMatch: Boolean = true,
    val danmakuOpacity: Float = 1.0f,
    val danmakuFontSize: Float = 0f,
    val danmakuDisplayArea: Float = 0.75f,
    val danmakuSpeedMultiplier: Float = 1.0f,
    val danmakuMaxOnScreen: Int = 0,
    val danmakuStrokeWidth: Float = 2.0f,
    val danmakuHideScroll: Boolean = false,
    val danmakuHideTop: Boolean = false,
    val danmakuHideBottom: Boolean = false,
    val danmakuHideColored: Boolean = false,
    val danmakuMergeDuplicates: Boolean = true,
    /** 三态粗体设置：null 表示跟随平台默认（TV 默认开、手机默认关），仅用户手动切换后写入显式布尔值。 */
    val danmakuBold: Boolean? = null,
    val danmakuBlockedKeywords: List<String> = emptyList(),
) {
    /** 任一子能力（弹幕或 Bangumi 评论）开启即为活跃状态。 */
    val anyFeatureEnabled: Boolean
        get() = danmakuFeatureEnabled || bangumiCommentsFeatureEnabled

    fun toDanmakuConfig(isTv: Boolean = false): DanmakuConfig = DanmakuConfig(
        enabled = danmakuEnabled,
        opacity = danmakuOpacity,
        fontSize = danmakuFontSize,
        displayArea = danmakuDisplayArea,
        speedMultiplier = danmakuSpeedMultiplier,
        strokeWidth = danmakuStrokeWidth,
        hideScroll = danmakuHideScroll,
        hideTop = danmakuHideTop,
        hideBottom = danmakuHideBottom,
        hideColored = danmakuHideColored,
        mergeDuplicates = danmakuMergeDuplicates,
        bold = danmakuBold ?: isTv,
        blockedKeywords = danmakuBlockedKeywords,
        timeOffsetSec = 0.0,
        engineType = DanmakuEngineType.ATLAS,
        maxOnScreen = danmakuMaxOnScreen,
    )

    fun withDanmakuConfig(config: DanmakuConfig, isTv: Boolean = false): AnimePluginSettings {
        val effectiveBold = danmakuBold ?: isTv
        val nextBold = if (config.bold == effectiveBold) danmakuBold else config.bold
        return copy(
            danmakuEnabled = config.enabled,
            danmakuOpacity = config.opacity,
            danmakuFontSize = config.fontSize,
            danmakuDisplayArea = config.displayArea,
            danmakuSpeedMultiplier = config.speedMultiplier,
            danmakuStrokeWidth = config.strokeWidth,
            danmakuHideScroll = config.hideScroll,
            danmakuHideTop = config.hideTop,
            danmakuHideBottom = config.hideBottom,
            danmakuHideColored = config.hideColored,
            danmakuMergeDuplicates = config.mergeDuplicates,
            danmakuBold = nextBold,
            danmakuBlockedKeywords = normalizeDanmakuBlockedKeywords(config.blockedKeywords),
            danmakuMaxOnScreen = config.maxOnScreen,
        )
    }

    fun matchOrder(): List<DanmakuMatchMethod> = parseDanmakuMatchOrder(danmakuMatchPriority)

    fun normalizedDandanplayBaseUrl(): String =
        parseHttpsBaseUrl(dandanplayBaseUrl).normalizedUrl ?: DEFAULT_DANDANPLAY_BASE_URL

    /** 返回允许自签 HTTPS 的弹弹play 自定义端点集合；走网关或官方端点恒返回空集合（严格 CA）。 */
    fun dandanplayInsecureOriginUrls(): Set<String> {
        if (dandanplayUseProxy || !dandanplayAllowInsecureTls) return emptySet()
        val resolved = normalizedDandanplayBaseUrl()
        if (resolved == DEFAULT_DANDANPLAY_BASE_URL) return emptySet()
        return setOf(resolved)
    }

    fun normalizedNetworkProxyUrl(): String =
        normalizePluginNetworkProxyUrl(networkProxyUrl) ?: ""

    /** 导出符合 `spec/schemas/settings.schema.json` 的规范设置投影，用于插件契约门禁校验。 */
    fun toCanonicalSchemaJson(): String {
        val safeBangumi = bangumiDataSource.normalizedForUse()
        val obj = buildJsonObject {
            putJsonObject("bangumiDataSource") {
                put("preset", safeBangumi.preset.name)
                put("apiBaseUrl", safeBangumi.customApiBaseUrl)
                put("nextApiBaseUrl", safeBangumi.customNextApiBaseUrl)
                put("imageBaseUrl", safeBangumi.customImageBaseUrl)
            }
            putJsonObject("dandanplay") {
                put("useProxy", dandanplayUseProxy)
                put("baseUrl", normalizedDandanplayBaseUrl())
                put("appId", dandanplayAppId)
                put("appSecret", dandanplayAppSecret)
                put("hashMaxBytes", PREFIX_HASH_MAX_BYTES)
            }
            put("networkProxyUrl", normalizedNetworkProxyUrl())
            putJsonObject("danmaku") {
                put("enabled", danmakuEnabled)
                put("opacity", danmakuOpacity.toDouble())
                put("speedMultiplier", danmakuSpeedMultiplier.toDouble())
                put("timeOffsetSec", 0.0)
            }
        }
        return CANONICAL_PRETTY_JSON.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), obj)
    }

    companion object {
        private val CANONICAL_PRETTY_JSON = Json { prettyPrint = true }
        const val DEFAULT_TMDB_MATCH_PATTERN = "tmdb(id)?[=-](\\d+)"
        const val DEFAULT_DANDANPLAY_BASE_URL = "https://api.dandanplay.net"
    }
}

internal fun parseStoredDanmakuMatchPriority(stored: String?): List<String> {
    if (stored == null) return DEFAULT_DANMAKU_MATCH_PRIORITY
    if (stored.isBlank()) return emptyList()
    return stored.split(',')
        .map(String::trim)
        .filter { it in KNOWN_DANMAKU_MATCH_METHODS }
        .distinct()
}

internal fun normalizeDanmakuBlockedKeywords(keywords: List<String>): List<String> =
    keywords.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(100)
        .toList()

internal fun parseDanmakuBlockedKeywords(stored: String?): List<String> {
    if (stored.isNullOrBlank()) return emptyList()
    return normalizeDanmakuBlockedKeywords(stored.split('\n', ',', '，'))
}

internal class AnimePluginSettingsStore(
    private val storage: Storage,
    private val secretStorage: SecretStorage,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(AnimePluginSettings())
    val state: StateFlow<AnimePluginSettings> = mutableState.asStateFlow()

    @Volatile
    private var loaded = false

    init {
        scope.launch { ensureLoaded() }
    }

    suspend fun ensureLoaded(): AnimePluginSettings {
        if (loaded) return mutableState.value
        return mutex.withLock {
            if (!loaded) {
                val read = readFromStorage()
                mutableState.value = read
                loaded = true
            }
            mutableState.value
        }
    }

    suspend fun update(transform: (AnimePluginSettings) -> AnimePluginSettings) {
        ensureLoaded()
        mutex.withLock {
            val old = mutableState.value
            val updated = transform(old)
            val normalized = updated.copy(
                bangumiDataSource = updated.bangumiDataSource.normalizedForUse(),
                dandanplayBaseUrl = updated.normalizedDandanplayBaseUrl(),
                dandanplayAllowInsecureTls = updated.dandanplayAllowInsecureTls &&
                    updated.normalizedDandanplayBaseUrl() != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL,
                networkProxyUrl = updated.normalizedNetworkProxyUrl(),
                danmakuMaxOnScreen = if (updated.danmakuMaxOnScreen == 150) 0 else updated.danmakuMaxOnScreen,
                danmakuDisplayArea = updated.danmakuDisplayArea.coerceIn(0.25f, 1.0f),
                danmakuBlockedKeywords = normalizeDanmakuBlockedKeywords(updated.danmakuBlockedKeywords),
            )
            if (normalized == old) return@withLock
            persist(old, normalized)
            mutableState.value = normalized
            io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools.configureProxyUrl(normalized.networkProxyUrl)
            io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools.configureCustomTlsOrigins(
                normalized.bangumiDataSource.insecureOriginUrls(),
            )
        }
    }

    private suspend fun readFromStorage(): AnimePluginSettings {
        val snapshot = storage.readSnapshot()
        fun readString(key: String, default: String? = null): String? =
            snapshot?.getString(key, default) ?: default

        val appId = snapshot?.getString("dandanplayAppId", "") ?: storage.getString("dandanplayAppId", "") ?: ""
        val secret = runCatching { secretStorage.getString(DANDANPLAY_SECRET_KEY) }.getOrNull() ?: ""
        val rawDandanBaseUrl = readString("dandanplayBaseUrl")
            ?: storage.getString("dandanplayBaseUrl", AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL)
            ?: AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
        val dandanBaseUrl = parseHttpsBaseUrl(rawDandanBaseUrl).normalizedUrl
            ?: AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL

        val danmakuFeatureEnabled = snapshot?.getBoolean("danmakuFeatureEnabled", true)
            ?: storage.getBoolean("danmakuFeatureEnabled", true)
        val bangumiCommentsFeatureEnabled = snapshot?.getBoolean("bangumiCommentsFeatureEnabled", true)
            ?: storage.getBoolean("bangumiCommentsFeatureEnabled", true)
        val portraitCommentsDefaultExpanded = snapshot?.getBoolean("portraitCommentsDefaultExpanded", true)
            ?: storage.getBoolean("portraitCommentsDefaultExpanded", true)
        val storedPriority = if (snapshot != null) {
            snapshot.getString("danmakuMatchPriority", null)
        } else {
            storage.getString("danmakuMatchPriority", null)
        }
        val matchPriority = parseStoredDanmakuMatchPriority(storedPriority)

        val dandanUseProxy = snapshot?.getBoolean("dandanplayUseProxy", true) ?: storage.getBoolean("dandanplayUseProxy", true)
        val rawNetworkProxy = readString("networkProxyUrl") ?: storage.getString("networkProxyUrl", "") ?: ""
        val networkProxyUrl = normalizePluginNetworkProxyUrl(rawNetworkProxy) ?: ""

        val rawPreset = readString("bangumiSourcePreset")
            ?: storage.getString("bangumiSourcePreset", BangumiSourcePreset.GATEWAY.name)
        val preset = runCatching { BangumiSourcePreset.valueOf(rawPreset.orEmpty()) }
            .getOrDefault(BangumiSourcePreset.GATEWAY)
        val bangumi = BangumiPluginSourceSettings(
            preset = preset,
            customSiteBaseUrl = readString("bangumiCustomSiteBaseUrl")
                ?: storage.getString("bangumiCustomSiteBaseUrl", OFFICIAL_BANGUMI_ENDPOINTS.siteBaseUrl)
                ?: OFFICIAL_BANGUMI_ENDPOINTS.siteBaseUrl,
            customApiBaseUrl = readString("bangumiCustomApiBaseUrl")
                ?: storage.getString("bangumiCustomApiBaseUrl", OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl)
                ?: OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
            customNextApiBaseUrl = readString("bangumiCustomNextApiBaseUrl")
                ?: storage.getString("bangumiCustomNextApiBaseUrl", OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl)
                ?: OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
            customImageBaseUrl = readString("bangumiCustomImageBaseUrl")
                ?: storage.getString("bangumiCustomImageBaseUrl", OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl)
                ?: OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
            thirdPartyDisclaimerAcceptedFor = readString("bangumiThirdPartyDisclaimerAcceptedFor")
                ?: storage.getString("bangumiThirdPartyDisclaimerAcceptedFor", "")
                ?: "",
            allowInsecureTls = snapshot?.getBoolean("bangumiCustomAllowInsecureTls", false)
                ?: storage.getBoolean("bangumiCustomAllowInsecureTls", false),
        ).normalizedForUse()

        val dandanAllowInsecureTls = (
            snapshot?.getBoolean("dandanplayAllowInsecureTls", false)
                ?: storage.getBoolean("dandanplayAllowInsecureTls", false)
            ) && dandanBaseUrl != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL

        val maxOnScreen = (readString("danmakuMaxOnScreen")
            ?: storage.getString("danmakuMaxOnScreen", "0"))?.toIntOrNull() ?: 0

        val storedBold = if (snapshot != null) {
            snapshot.getString("danmakuBold", null)
        } else {
            storage.getString("danmakuBold", null)
        }?.toBooleanStrictOrNull()
        val storedKeywords = readString("danmakuBlockedKeywords")
            ?: storage.getString("danmakuBlockedKeywords", "")
            ?: ""

        return AnimePluginSettings(
            danmakuFeatureEnabled = danmakuFeatureEnabled,
            bangumiCommentsFeatureEnabled = bangumiCommentsFeatureEnabled,
            portraitCommentsDefaultExpanded = portraitCommentsDefaultExpanded,
            bangumiDataSource = bangumi,
            dandanplayUseProxy = dandanUseProxy,
            dandanplayAppId = appId,
            dandanplayAppSecret = secret,
            dandanplayBaseUrl = dandanBaseUrl,
            dandanplayAllowInsecureTls = dandanAllowInsecureTls,
            networkProxyUrl = networkProxyUrl,
            tmdbIdMatchPattern = readString("tmdbIdMatchPattern")
                ?: storage.getString("tmdbIdMatchPattern", AnimePluginSettings.DEFAULT_TMDB_MATCH_PATTERN)
                ?: AnimePluginSettings.DEFAULT_TMDB_MATCH_PATTERN,
            danmakuMatchPriority = matchPriority,
            danmakuEnabled = snapshot?.getBoolean("danmakuEnabled", true) ?: storage.getBoolean("danmakuEnabled", true),
            danmakuShowMatchToast = snapshot?.getBoolean("danmakuShowMatchToast", false)
                ?: storage.getBoolean("danmakuShowMatchToast", false),
            danmakuAutoManualMatch = snapshot?.getBoolean("danmakuAutoManualMatch", true)
                ?: storage.getBoolean("danmakuAutoManualMatch", true),
            danmakuOpacity = (readString("danmakuOpacity")
                ?: storage.getString("danmakuOpacity", "1.0"))?.toFloatOrNull() ?: 1.0f,
            danmakuFontSize = (readString("danmakuFontSize")
                ?: storage.getString("danmakuFontSize", "0"))?.toFloatOrNull() ?: 0f,
            danmakuDisplayArea = ((readString("danmakuDisplayArea")
                ?: storage.getString("danmakuDisplayArea", "0.75"))?.toFloatOrNull() ?: 0.75f).coerceIn(0.25f, 1.0f),
            danmakuSpeedMultiplier = (readString("danmakuSpeedMultiplier")
                ?: storage.getString("danmakuSpeedMultiplier", "1.0"))?.toFloatOrNull() ?: 1.0f,
            danmakuMaxOnScreen = if (maxOnScreen == 150) 0 else maxOnScreen,
            danmakuStrokeWidth = (readString("danmakuStrokeWidth")
                ?: storage.getString("danmakuStrokeWidth", "2.0"))?.toFloatOrNull() ?: 2.0f,
            danmakuHideScroll = snapshot?.getBoolean("danmakuHideScroll", false)
                ?: storage.getBoolean("danmakuHideScroll", false),
            danmakuHideTop = snapshot?.getBoolean("danmakuHideTop", false)
                ?: storage.getBoolean("danmakuHideTop", false),
            danmakuHideBottom = snapshot?.getBoolean("danmakuHideBottom", false)
                ?: storage.getBoolean("danmakuHideBottom", false),
            danmakuHideColored = snapshot?.getBoolean("danmakuHideColored", false)
                ?: storage.getBoolean("danmakuHideColored", false),
            danmakuMergeDuplicates = snapshot?.getBoolean("danmakuMergeDuplicates", true)
                ?: storage.getBoolean("danmakuMergeDuplicates", true),
            danmakuBold = storedBold,
            danmakuBlockedKeywords = parseDanmakuBlockedKeywords(storedKeywords),
        )
    }

    private suspend fun persist(old: AnimePluginSettings, s: AnimePluginSettings) {
        if (old.dandanplayAppSecret != s.dandanplayAppSecret) {
            if (s.dandanplayAppSecret.isEmpty()) {
                runCatching { secretStorage.remove(DANDANPLAY_SECRET_KEY) }
            } else {
                runCatching { secretStorage.putString(DANDANPLAY_SECRET_KEY, s.dandanplayAppSecret) }
            }
        }
        storage.edit {
            putBoolean("danmakuFeatureEnabled", s.danmakuFeatureEnabled)
            putBoolean("bangumiCommentsFeatureEnabled", s.bangumiCommentsFeatureEnabled)
            putBoolean("portraitCommentsDefaultExpanded", s.portraitCommentsDefaultExpanded)
            putString("bangumiSourcePreset", s.bangumiDataSource.preset.name)
            putString("bangumiCustomSiteBaseUrl", s.bangumiDataSource.customSiteBaseUrl)
            putString("bangumiCustomApiBaseUrl", s.bangumiDataSource.customApiBaseUrl)
            putString("bangumiCustomNextApiBaseUrl", s.bangumiDataSource.customNextApiBaseUrl)
            putString("bangumiCustomImageBaseUrl", s.bangumiDataSource.customImageBaseUrl)
            putString("bangumiThirdPartyDisclaimerAcceptedFor", s.bangumiDataSource.thirdPartyDisclaimerAcceptedFor)
            putBoolean("bangumiCustomAllowInsecureTls", s.bangumiDataSource.allowInsecureTls)
            putString("tmdbIdMatchPattern", s.tmdbIdMatchPattern)
            putString("danmakuMatchPriority", s.danmakuMatchPriority.joinToString(","))
            putBoolean("dandanplayUseProxy", s.dandanplayUseProxy)
            putString("dandanplayAppId", s.dandanplayAppId)
            putString("dandanplayBaseUrl", s.normalizedDandanplayBaseUrl())
            putBoolean("dandanplayAllowInsecureTls", s.dandanplayAllowInsecureTls)
            putString("networkProxyUrl", s.normalizedNetworkProxyUrl())
            putBoolean("danmakuEnabled", s.danmakuEnabled)
            putBoolean("danmakuShowMatchToast", s.danmakuShowMatchToast)
            putBoolean("danmakuAutoManualMatch", s.danmakuAutoManualMatch)
            putString("danmakuOpacity", s.danmakuOpacity.toString())
            putString("danmakuFontSize", s.danmakuFontSize.toString())
            putString("danmakuDisplayArea", s.danmakuDisplayArea.toString())
            putString("danmakuSpeedMultiplier", s.danmakuSpeedMultiplier.toString())
            putString("danmakuMaxOnScreen", s.danmakuMaxOnScreen.toString())
            putString("danmakuStrokeWidth", s.danmakuStrokeWidth.toString())
            putBoolean("danmakuHideScroll", s.danmakuHideScroll)
            putBoolean("danmakuHideTop", s.danmakuHideTop)
            putBoolean("danmakuHideBottom", s.danmakuHideBottom)
            putBoolean("danmakuHideColored", s.danmakuHideColored)
            putBoolean("danmakuMergeDuplicates", s.danmakuMergeDuplicates)
            if (s.danmakuBold == null) {
                remove("danmakuBold")
            } else {
                putString("danmakuBold", s.danmakuBold.toString())
            }
            putString("danmakuBlockedKeywords", s.danmakuBlockedKeywords.joinToString("\n"))
        }
    }

    suspend fun exportBackupData(
        includeSecrets: Boolean,
        opaquePayloadJson: String? = null,
    ): ExtensionBackupData {
        val s = ensureLoaded()
        val settingsMap = linkedMapOf(
            "danmakuFeatureEnabled" to s.danmakuFeatureEnabled.toString(),
            "bangumiCommentsFeatureEnabled" to s.bangumiCommentsFeatureEnabled.toString(),
            "portraitCommentsDefaultExpanded" to s.portraitCommentsDefaultExpanded.toString(),
            "bangumiSourcePreset" to s.bangumiDataSource.preset.name,
            "bangumiCustomSiteBaseUrl" to s.bangumiDataSource.customSiteBaseUrl,
            "bangumiCustomApiBaseUrl" to s.bangumiDataSource.customApiBaseUrl,
            "bangumiCustomNextApiBaseUrl" to s.bangumiDataSource.customNextApiBaseUrl,
            "bangumiCustomImageBaseUrl" to s.bangumiDataSource.customImageBaseUrl,
            "bangumiThirdPartyDisclaimerAcceptedFor" to s.bangumiDataSource.thirdPartyDisclaimerAcceptedFor,
            "bangumiCustomAllowInsecureTls" to s.bangumiDataSource.allowInsecureTls.toString(),
            "tmdbIdMatchPattern" to s.tmdbIdMatchPattern,
            "danmakuMatchPriority" to s.danmakuMatchPriority.joinToString(","),
            "dandanplayUseProxy" to s.dandanplayUseProxy.toString(),
            "dandanplayAppId" to s.dandanplayAppId,
            "dandanplayBaseUrl" to s.normalizedDandanplayBaseUrl(),
            "dandanplayAllowInsecureTls" to s.dandanplayAllowInsecureTls.toString(),
            "networkProxyUrl" to s.normalizedNetworkProxyUrl(),
            "danmakuEnabled" to s.danmakuEnabled.toString(),
            "danmakuShowMatchToast" to s.danmakuShowMatchToast.toString(),
            "danmakuAutoManualMatch" to s.danmakuAutoManualMatch.toString(),
            "danmakuOpacity" to s.danmakuOpacity.toString(),
            "danmakuFontSize" to s.danmakuFontSize.toString(),
            "danmakuDisplayArea" to s.danmakuDisplayArea.toString(),
            "danmakuSpeedMultiplier" to s.danmakuSpeedMultiplier.toString(),
            "danmakuMaxOnScreen" to s.danmakuMaxOnScreen.toString(),
            "danmakuStrokeWidth" to s.danmakuStrokeWidth.toString(),
            "danmakuHideScroll" to s.danmakuHideScroll.toString(),
            "danmakuHideTop" to s.danmakuHideTop.toString(),
            "danmakuHideBottom" to s.danmakuHideBottom.toString(),
            "danmakuHideColored" to s.danmakuHideColored.toString(),
            "danmakuMergeDuplicates" to s.danmakuMergeDuplicates.toString(),
            "danmakuBlockedKeywords" to s.danmakuBlockedKeywords.joinToString("\n"),
        )
        s.danmakuBold?.let { settingsMap["danmakuBold"] = it.toString() }
        val secretsMap = if (includeSecrets && s.dandanplayAppSecret.isNotEmpty()) {
            mapOf(DANDANPLAY_SECRET_KEY to s.dandanplayAppSecret)
        } else {
            emptyMap()
        }
        return ExtensionBackupData(
            settings = settingsMap,
            secrets = secretsMap,
            opaquePayloadJson = opaquePayloadJson,
        )
    }

    suspend fun importBackupData(
        data: ExtensionBackupData,
        includeSecrets: Boolean,
    ) {
        val m = data.settings
        if (m.isEmpty() && (!includeSecrets || data.secrets.isEmpty())) return
        update { cur ->
            val preset = m["bangumiSourcePreset"]?.let { raw ->
                runCatching { BangumiSourcePreset.valueOf(raw) }.getOrNull()
            } ?: cur.bangumiDataSource.preset
            val restoredBangumi = cur.bangumiDataSource.copy(
                preset = preset,
                customSiteBaseUrl = m["bangumiCustomSiteBaseUrl"] ?: cur.bangumiDataSource.customSiteBaseUrl,
                customApiBaseUrl = m["bangumiCustomApiBaseUrl"] ?: cur.bangumiDataSource.customApiBaseUrl,
                customNextApiBaseUrl = m["bangumiCustomNextApiBaseUrl"] ?: cur.bangumiDataSource.customNextApiBaseUrl,
                customImageBaseUrl = m["bangumiCustomImageBaseUrl"] ?: cur.bangumiDataSource.customImageBaseUrl,
                thirdPartyDisclaimerAcceptedFor = m["bangumiThirdPartyDisclaimerAcceptedFor"]
                    ?: cur.bangumiDataSource.thirdPartyDisclaimerAcceptedFor,
                allowInsecureTls = m["bangumiCustomAllowInsecureTls"]?.toBooleanStrictOrNull()
                    ?: cur.bangumiDataSource.allowInsecureTls,
            )
            cur.copy(
                danmakuFeatureEnabled = m["danmakuFeatureEnabled"]?.toBooleanStrictOrNull() ?: cur.danmakuFeatureEnabled,
                bangumiCommentsFeatureEnabled = m["bangumiCommentsFeatureEnabled"]?.toBooleanStrictOrNull()
                    ?: cur.bangumiCommentsFeatureEnabled,
                portraitCommentsDefaultExpanded = m["portraitCommentsDefaultExpanded"]?.toBooleanStrictOrNull()
                    ?: cur.portraitCommentsDefaultExpanded,
                bangumiDataSource = restoredBangumi,
                dandanplayUseProxy = m["dandanplayUseProxy"]?.toBooleanStrictOrNull() ?: cur.dandanplayUseProxy,
                dandanplayAppId = m["dandanplayAppId"] ?: cur.dandanplayAppId,
                dandanplayAppSecret = if (includeSecrets && data.secrets.containsKey(DANDANPLAY_SECRET_KEY)) {
                    data.secrets[DANDANPLAY_SECRET_KEY].orEmpty()
                } else {
                    cur.dandanplayAppSecret
                },
                dandanplayBaseUrl = m["dandanplayBaseUrl"] ?: cur.dandanplayBaseUrl,
                dandanplayAllowInsecureTls = m["dandanplayAllowInsecureTls"]?.toBooleanStrictOrNull()
                    ?: cur.dandanplayAllowInsecureTls,
                networkProxyUrl = m["networkProxyUrl"] ?: cur.networkProxyUrl,
                tmdbIdMatchPattern = m["tmdbIdMatchPattern"] ?: cur.tmdbIdMatchPattern,
                danmakuMatchPriority = m["danmakuMatchPriority"]?.let(::parseStoredDanmakuMatchPriority)
                    ?: cur.danmakuMatchPriority,
                danmakuEnabled = m["danmakuEnabled"]?.toBooleanStrictOrNull() ?: cur.danmakuEnabled,
                danmakuShowMatchToast = m["danmakuShowMatchToast"]?.toBooleanStrictOrNull() ?: cur.danmakuShowMatchToast,
                danmakuAutoManualMatch = m["danmakuAutoManualMatch"]?.toBooleanStrictOrNull() ?: cur.danmakuAutoManualMatch,
                danmakuOpacity = m["danmakuOpacity"]?.toFloatOrNull() ?: cur.danmakuOpacity,
                danmakuFontSize = m["danmakuFontSize"]?.toFloatOrNull() ?: cur.danmakuFontSize,
                danmakuDisplayArea = m["danmakuDisplayArea"]?.toFloatOrNull() ?: cur.danmakuDisplayArea,
                danmakuSpeedMultiplier = m["danmakuSpeedMultiplier"]?.toFloatOrNull() ?: cur.danmakuSpeedMultiplier,
                danmakuMaxOnScreen = m["danmakuMaxOnScreen"]?.toIntOrNull() ?: cur.danmakuMaxOnScreen,
                danmakuStrokeWidth = m["danmakuStrokeWidth"]?.toFloatOrNull() ?: cur.danmakuStrokeWidth,
                danmakuHideScroll = m["danmakuHideScroll"]?.toBooleanStrictOrNull() ?: cur.danmakuHideScroll,
                danmakuHideTop = m["danmakuHideTop"]?.toBooleanStrictOrNull() ?: cur.danmakuHideTop,
                danmakuHideBottom = m["danmakuHideBottom"]?.toBooleanStrictOrNull() ?: cur.danmakuHideBottom,
                danmakuHideColored = m["danmakuHideColored"]?.toBooleanStrictOrNull() ?: cur.danmakuHideColored,
                danmakuMergeDuplicates = m["danmakuMergeDuplicates"]?.toBooleanStrictOrNull() ?: cur.danmakuMergeDuplicates,
                danmakuBold = if ("danmakuBold" in m) m["danmakuBold"]?.toBooleanStrictOrNull() else cur.danmakuBold,
                danmakuBlockedKeywords = m["danmakuBlockedKeywords"]?.let(::parseDanmakuBlockedKeywords)
                    ?: cur.danmakuBlockedKeywords,
            )
        }
    }

    private companion object {
        const val DANDANPLAY_SECRET_KEY = "dandanplayAppSecret"
    }
}
