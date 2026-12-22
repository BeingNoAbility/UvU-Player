package io.github.beingnoability.uvuplayer.plugin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuAutoMatchRequest
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuBackendError
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuManualSelection
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSourceBackend
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.render.DanmakuLayer
import io.github.beingnoability.uvuplayer.danmaku.source.BiliXmlSource
import io.github.beingnoability.uvuplayer.danmaku.source.DEFAULT_DANMAKU_PROVIDER_ID
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayApi
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayDanmakuBackend
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayProxyConfig
import io.github.beingnoability.uvuplayer.danmaku.source.FolderDanmakuBinding
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.danmaku.source.canWriteFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.danmaku.source.danmakuManualCacheKey
import io.github.beingnoability.uvuplayer.danmaku.source.shouldUseFolderDanmakuBinding
import io.github.beingnoability.uvuplayer.domain.CrossSourceHintKeys
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.plugin.anime.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal sealed interface DanmakuMatchStatus {
    data object Idle : DanmakuMatchStatus
    data object Matching : DanmakuMatchStatus
    data class Matched(
        val method: DanmakuMatchMethod,
        val seriesTitle: String,
        val episodeTitle: String,
        val count: Int,
    ) : DanmakuMatchStatus
    /** 用户显式设为无弹幕（置空）：持久化锁定，本集不再自动匹配。 */
    data object ClearedByUser : DanmakuMatchStatus
    data object NoMatch : DanmakuMatchStatus
    data class NetworkError(val detail: String) : DanmakuMatchStatus
    data class RateLimited(val retryAfterSec: Long?) : DanmakuMatchStatus
    data class AuthError(val detail: String) : DanmakuMatchStatus
}

internal data class DanmakuAutoMatchOutcome(
    val matched: Boolean,
    val suppressedByManualEmpty: Boolean = false,
    val terminalError: DanmakuMatchStatus? = null,
    val crossSourceHints: Map<String, String> = emptyMap(),
)

/**
 * 平台无关弹幕会话子模块：
 * 仅依赖 [DanmakuSourceBackend] 契约，负责显式置空短路、旁挂 XML、单集/目录缓存、
 * 自动匹配、跨源只读线索反救、手动匹配写盘与 Atlas 硬件图集叠层渲染。
 */
internal class DanmakuSessionFeature(
    private val session: ExtensionPlayerSession,
    private val identity: EpisodeIdentityCoordinator,
    private val settingsStore: AnimePluginSettingsStore,
    private val manualMatchRepo: ManualMatchCacheRepository,
    private val mediaKeyIndex: AnimePluginMediaKeyIndex,
    private val httpClientProvider: ExtensionHttpClientProvider,
    private val scope: CoroutineScope,
    private val onStateChanged: () -> Unit,
    private val backendFactory: ((AnimePluginSettings) -> DanmakuSourceBackend?)? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    var entries by mutableStateOf<List<DanmakuEntry>>(emptyList())
        private set

    var matchStatus by mutableStateOf<DanmakuMatchStatus>(DanmakuMatchStatus.Idle)
        private set

    var activeConfig by mutableStateOf(settingsStore.state.value.toDanmakuConfig(isTv = session.isTvDevice))
        private set

    /** 单集会话态弹幕时间偏移（初始化为后端官方 `shiftSec`，绝不写入全局设置跨番污染）。 */
    var sessionTimeOffsetSec by mutableStateOf(0.0)
        private set

    var officialShiftSec by mutableStateOf(0.0)
        private set

    var currentMatchMethod: DanmakuMatchMethod? = null
        private set
    var currentSeriesId: String? = null
        private set
    var currentSeriesTitle: String? = null
        private set
    var currentCrossSourceHints: Map<String, String> = emptyMap()
        private set

    var danmakuEpoch: Long = 0L
        private set
    var manualDanmakuEpoch: Long = 0L
        private set

    private var activeSettings = settingsStore.state.value
    private var activeDandanInsecureOrigins = activeSettings.dandanplayInsecureOriginUrls()

    val isManuallyCleared: Boolean
        get() = matchStatus is DanmakuMatchStatus.ClearedByUser

    val isLockedByHighConfidence: Boolean
        get() = isManuallyCleared || currentMatchMethod in HIGH_CONFIDENCE_METHODS || manualDanmakuEpoch > 0L

    fun applySettings(settings: AnimePluginSettings) {
        val retiredDandanOrigins = activeDandanInsecureOrigins - settings.dandanplayInsecureOriginUrls()
        retiredDandanOrigins.forEach { httpClientProvider.evictOriginByUrl(it) }
        activeSettings = settings
        activeDandanInsecureOrigins = settings.dandanplayInsecureOriginUrls()
        // 重建 activeConfig 时强制保留本集会话时间偏移，防止调节透明度/字号冲掉单集偏移
        activeConfig = settings.toDanmakuConfig(isTv = session.isTvDevice).copy(timeOffsetSec = sessionTimeOffsetSec)
        if (!settings.danmakuFeatureEnabled) {
            entries = emptyList()
            matchStatus = DanmakuMatchStatus.Idle
        }
    }

    fun buildBackend(settings: AnimePluginSettings = activeSettings): DanmakuSourceBackend? {
        backendFactory?.let { return it(settings) }
        val api = buildDandanApi(settings) ?: return null
        return DandanplayDanmakuBackend(
            api = api,
            matchConfig = DanmakuMatchConfig(
                tmdbIdMatchPattern = settings.tmdbIdMatchPattern,
                matchOrder = settings.matchOrder(),
            ),
            displayName = "Dandanplay",
        )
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

    fun toggleOverlay() {
        if (!activeSettings.danmakuFeatureEnabled) return
        val next = activeConfig.copy(enabled = !activeConfig.enabled)
        activeConfig = next
        onStateChanged()
        scope.launch { settingsStore.update { it.withDanmakuConfig(next, isTv = session.isTvDevice) } }
        session.showToast(
            if (next.enabled) {
                session.context.localizedStringOrFallback(R.string.anime_toast_danmaku_enabled, "Danmaku enabled")
            } else {
                session.context.localizedStringOrFallback(R.string.anime_toast_danmaku_disabled, "Danmaku disabled")
            },
        )
    }

    fun updateConfig(next: DanmakuConfig) {
        val clampedOffset = next.timeOffsetSec.coerceIn(-60.0, 60.0)
        sessionTimeOffsetSec = clampedOffset
        val normalizedNext = next.copy(timeOffsetSec = clampedOffset)
        activeConfig = normalizedNext
        onStateChanged()
        scope.launch {
            settingsStore.update { it.withDanmakuConfig(normalizedNext, isTv = session.isTvDevice) }
        }
    }

    private fun applyOfficialShift(shiftSec: Double) {
        officialShiftSec = shiftSec.coerceIn(-60.0, 60.0)
        sessionTimeOffsetSec = officialShiftSec
        activeConfig = activeConfig.copy(timeOffsetSec = sessionTimeOffsetSec)
    }

    suspend fun runSidecarAndAutoMatch(
        settings: AnimePluginSettings,
        backend: DanmakuSourceBackend?,
    ): DanmakuAutoMatchOutcome {
        val startDmEpoch = danmakuEpoch
        val signals = identity.currentSignals
        val metadataBag = identity.metadataBag
        val seasonHint = identity.resolveSeasonHint(signals)
        val episodeHint = identity.resolveEpisodeHint(signals)
        val folderCacheKey = identity.folderCacheKey

        val directCacheKey = identity.directMatchCacheKey()
        val fallbackKey = identity.fallbackMatchCacheKey()

        // -1. 最高优先级：用户显式置空单集覆盖检查（零网络/零哈希，优先于旁挂 XML、目录绑定与自动匹配）
        val quickCachedEntry = withContext(Dispatchers.IO) {
            directCacheKey?.let { manualMatchRepo.load(it) }
                ?: fallbackKey?.takeIf { it != directCacheKey }?.let { manualMatchRepo.load(it) }
        }
        if (quickCachedEntry != null && quickCachedEntry.explicitlyEmpty) {
            if (danmakuEpoch == startDmEpoch) {
                entries = emptyList()
                currentMatchMethod = DanmakuMatchMethod.MANUAL
                currentSeriesId = null
                currentSeriesTitle = null
                currentCrossSourceHints = emptyMap()
                officialShiftSec = 0.0
                sessionTimeOffsetSec = 0.0
                activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
                matchStatus = DanmakuMatchStatus.ClearedByUser
            }
            return DanmakuAutoMatchOutcome(matched = false, suppressedByManualEmpty = true)
        }

        var matchedSeriesId: String? = null
        var matchedSeriesTitle: String? = null
        var crossHints: Map<String, String> = emptyMap()
        var danmakuMatched = false
        var terminalErrorStatus: DanmakuMatchStatus? = null
        var suppressedByManualEmpty = false
        matchStatus = DanmakuMatchStatus.Matching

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
            if (danmakuEpoch != startDmEpoch) {
                return DanmakuAutoMatchOutcome(matched = false)
            }
            entries = sidecarParsed
            currentMatchMethod = DanmakuMatchMethod.BILI_XML
            matchStatus = DanmakuMatchStatus.Matched(
                method = DanmakuMatchMethod.BILI_XML,
                seriesTitle = identity.cleanedFileName,
                episodeTitle = "",
                count = sidecarParsed.size,
            )
            danmakuMatched = true
            if (settings.danmakuShowMatchToast) {
                session.showToast(
                    session.context.localizedStringOrFallback(
                        R.string.anime_toast_sidecar_xml_loaded,
                        "Loaded sidecar XML danmaku (${sidecarParsed.size})",
                        sidecarParsed.size,
                    ),
                )
            }
        }

        if (!danmakuMatched && backend != null && backend.isConfigured) {
            withContext(Dispatchers.IO) {
                var cachedHash: Pair<Long, String>? = null
                suspend fun lazyHash(): Pair<Long, String>? {
                    if (cachedHash == null) cachedHash = identity.computeLazyHash()
                    return cachedHash
                }

                val cachedEntry = quickCachedEntry
                    ?: if (session.media.stableRemoteKey == null) {
                        lazyHash()?.second?.let { h -> manualMatchRepo.load(h) }
                    } else null

                // 本地文件按哈希命中的显式置空覆盖同样立即短路
                if (cachedEntry != null && cachedEntry.explicitlyEmpty) {
                    suppressedByManualEmpty = true
                    withContext(mainDispatcher) {
                        if (danmakuEpoch == startDmEpoch) {
                            entries = emptyList()
                            currentMatchMethod = DanmakuMatchMethod.MANUAL
                            matchStatus = DanmakuMatchStatus.ClearedByUser
                        }
                    }
                    return@withContext
                }

                val baseRequest = DanmakuAutoMatchRequest(
                    fileName = identity.cleanedFileName,
                    urlOrPath = session.media.urlOrPath,
                    signals = signals,
                    seasonHint = seasonHint,
                    episodeHint = episodeHint,
                    episodeOrdinalHint = metadataBag.episodeNumber?.takeIf { it > 0 },
                    episodeOffsetHint = identity.episodeOffsetHint,
                    seriesTitleHint = metadataBag.seriesTitle,
                    externalIds = metadataBag.externalIds,
                    hashProvider = { lazyHash() },
                )

                // 1. 单集缓存命中
                if (cachedEntry != null &&
                    cachedEntry.providerId == backend.providerId &&
                    cachedEntry.episodeId.isNotBlank() &&
                    shouldPreferManualMatchCacheEntry(cachedEntry, metadataBag)
                ) {
                    val fetchRes = backend.fetchDanmaku(cachedEntry.episodeId)
                    val fetched = fetchRes.getOrDefault(emptyList())
                    if (fetched.isNotEmpty()) {
                        val method = runCatching { DanmakuMatchMethod.valueOf(cachedEntry.matchMethod.orEmpty()) }
                            .getOrDefault(DanmakuMatchMethod.DANDANPLAY_DATABASE)
                        withContext(mainDispatcher) {
                            if (danmakuEpoch == startDmEpoch) {
                                entries = fetched
                                currentMatchMethod = method
                                matchStatus = DanmakuMatchStatus.Matched(
                                    method = method,
                                    seriesTitle = cachedEntry.seriesTitle,
                                    episodeTitle = cachedEntry.episodeTitle,
                                    count = fetched.size,
                                )
                                if (settings.danmakuShowMatchToast) {
                                    session.showToast(
                                        session.context.localizedStringOrFallback(
                                            R.string.anime_toast_danmaku_loaded_cache,
                                            "Danmaku loaded (cached: ${cachedEntry.seriesTitle})",
                                            cachedEntry.seriesTitle,
                                        ),
                                    )
                                }
                            }
                        }
                        matchedSeriesId = cachedEntry.seriesId.takeIf { it.isNotBlank() }
                        matchedSeriesTitle = cachedEntry.seriesTitle.takeIf { it.isNotBlank() }
                        crossHints = buildMap {
                            matchedSeriesTitle?.let { put(CrossSourceHintKeys.SERIES_TITLE, it) }
                        }
                        danmakuMatched = true
                    } else if (fetchRes.isFailure) {
                        terminalErrorStatus = backend.classifyError(fetchRes.exceptionOrNull())?.toUiStatus()
                    }
                }

                // 1.5 同目录弹幕绑定传播（FolderDanmakuBinding）
                if (!danmakuMatched && !metadataBag.hasStructuredIdentifiers && !folderCacheKey.isNullOrBlank()) {
                    val folderBinding = manualMatchRepo.loadFolder(folderCacheKey)
                    if (folderBinding != null &&
                        folderBinding.providerId == backend.providerId &&
                        shouldUseFolderDanmakuBinding(folderBinding, signals)
                    ) {
                        val folderOutcome = backend.matchFromFolderBinding(folderBinding, baseRequest)
                        val located = folderOutcome.matched
                        if (located != null) {
                            val fetchRes = backend.fetchDanmaku(located.episodeId)
                            val fetched = fetchRes.getOrDefault(emptyList())
                            if (fetched.isNotEmpty()) {
                                withContext(mainDispatcher) {
                                    if (danmakuEpoch == startDmEpoch) {
                                        entries = fetched
                                        currentMatchMethod = located.matchMethod
                                        matchStatus = DanmakuMatchStatus.Matched(
                                            method = located.matchMethod,
                                            seriesTitle = located.seriesTitle,
                                            episodeTitle = located.episodeTitle,
                                            count = fetched.size,
                                        )
                                        if (settings.danmakuShowMatchToast) {
                                            session.showToast(
                                                session.context.localizedStringOrFallback(
                                                    R.string.anime_toast_danmaku_matched_folder,
                                                    "Danmaku matched: folder binding (${located.seriesTitle})",
                                                    located.seriesTitle,
                                                ),
                                            )
                                        }
                                    }
                                }
                                matchedSeriesId = located.seriesId
                                matchedSeriesTitle = located.seriesTitle
                                crossHints = located.crossSourceHints
                                danmakuMatched = true
                                val saveKey = directCacheKey ?: cachedHash?.second
                                if (saveKey != null) {
                                    manualMatchRepo.save(
                                        saveKey,
                                        ManualMatchCacheEntry(
                                            episodeId = located.episodeId,
                                            seriesId = located.seriesId,
                                            seriesTitle = located.seriesTitle,
                                            episodeTitle = located.episodeTitle,
                                            updatedAt = System.currentTimeMillis(),
                                            providerId = backend.providerId,
                                            matchMethod = DanmakuMatchMethod.DANDANPLAY_DATABASE.name,
                                        ),
                                    )
                                    mediaKeyIndex.link(
                                        session.media.mediaKey,
                                        matchCacheKey = saveKey,
                                        folderCacheKey = folderCacheKey,
                                    )
                                }
                            } else if (fetchRes.isFailure) {
                                terminalErrorStatus = backend.classifyError(fetchRes.exceptionOrNull())?.toUiStatus()
                            }
                        } else if (folderOutcome.error != null) {
                            terminalErrorStatus = folderOutcome.error?.toUiStatus()
                        }
                    }
                }

                // 2. 后端自动匹配
                if (!danmakuMatched && terminalErrorStatus == null) {
                    val outcome = backend.autoMatch(baseRequest)
                    if (outcome.error != null) {
                        terminalErrorStatus = outcome.error?.toUiStatus()
                    }
                    val matched = outcome.matched
                    if (matched != null) {
                        val fetchRes = backend.fetchDanmaku(matched.episodeId)
                        if (fetchRes.isFailure) {
                            terminalErrorStatus = backend.classifyError(fetchRes.exceptionOrNull())?.toUiStatus()
                        }
                        val fetched = fetchRes.getOrDefault(emptyList())
                        if (fetched.isNotEmpty() || fetchRes.isSuccess) {
                            withContext(mainDispatcher) {
                                if (danmakuEpoch == startDmEpoch) {
                                    entries = fetched
                                    currentMatchMethod = matched.matchMethod
                                    if (matched.shiftSec != 0) {
                                        applyOfficialShift(matched.shiftSec.toDouble())
                                    }
                                    matchStatus = DanmakuMatchStatus.Matched(
                                        method = matched.matchMethod,
                                        seriesTitle = matched.seriesTitle,
                                        episodeTitle = matched.episodeTitle,
                                        count = fetched.size,
                                    )
                                    if (settings.danmakuShowMatchToast) {
                                        val methodText = matchMethodLabel(matched.matchMethod)
                                        session.showToast(
                                            session.context.localizedStringOrFallback(
                                                R.string.anime_toast_danmaku_matched_method,
                                                "Danmaku matched: $methodText (${matched.seriesTitle})",
                                                methodText,
                                                matched.seriesTitle,
                                            ),
                                        )
                                    }
                                }
                            }
                            matchedSeriesId = matched.seriesId
                            matchedSeriesTitle = matched.seriesTitle
                            crossHints = matched.crossSourceHints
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
                                        seriesId = matched.seriesId,
                                        seriesTitle = matched.seriesTitle,
                                        episodeTitle = matched.episodeTitle,
                                        updatedAt = System.currentTimeMillis(),
                                        providerId = backend.providerId,
                                        matchMethod = matched.matchMethod.name,
                                    ),
                                    ttlMillis = autoTtl,
                                )
                                mediaKeyIndex.link(
                                    session.media.mediaKey,
                                    matchCacheKey = saveKey,
                                    folderCacheKey = folderCacheKey,
                                )
                            }
                            if (!matched.ambiguous &&
                                matched.matchMethod in AUTO_FOLDER_BINDING_METHODS &&
                                canWriteFolderDanmakuBinding(folderCacheKey, signals, episodeHint, episodeHint)
                            ) {
                                manualMatchRepo.saveFolder(
                                    folderCacheKey = folderCacheKey!!,
                                    binding = FolderDanmakuBinding(
                                        seriesId = matched.seriesId,
                                        seriesTitle = matched.seriesTitle,
                                        providerId = backend.providerId,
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
                    } else if (cachedEntry != null &&
                        cachedEntry.providerId == backend.providerId &&
                        cachedEntry.episodeId.isNotBlank()
                    ) {
                        val fetched = backend.fetchDanmaku(cachedEntry.episodeId).getOrDefault(emptyList())
                        if (fetched.isNotEmpty()) {
                            val method = runCatching { DanmakuMatchMethod.valueOf(cachedEntry.matchMethod.orEmpty()) }
                                .getOrDefault(DanmakuMatchMethod.DANDANPLAY_DATABASE)
                            withContext(mainDispatcher) {
                                if (danmakuEpoch == startDmEpoch) {
                                    entries = fetched
                                    currentMatchMethod = method
                                    matchStatus = DanmakuMatchStatus.Matched(
                                        method = method,
                                        seriesTitle = cachedEntry.seriesTitle,
                                        episodeTitle = cachedEntry.episodeTitle,
                                        count = fetched.size,
                                    )
                                }
                            }
                            matchedSeriesId = cachedEntry.seriesId.takeIf { it.isNotBlank() }
                            matchedSeriesTitle = cachedEntry.seriesTitle.takeIf { it.isNotBlank() }
                            crossHints = buildMap {
                                matchedSeriesTitle?.let { put(CrossSourceHintKeys.SERIES_TITLE, it) }
                            }
                            danmakuMatched = true
                        }
                    }
                }
            }
        }

        if (danmakuEpoch == startDmEpoch) {
            currentSeriesId = matchedSeriesId
            currentSeriesTitle = matchedSeriesTitle
            currentCrossSourceHints = crossHints
        }
        return DanmakuAutoMatchOutcome(
            matched = danmakuMatched,
            suppressedByManualEmpty = suppressedByManualEmpty,
            terminalError = terminalErrorStatus,
            crossSourceHints = crossHints,
        )
    }

    /** 按需向后端补取已匹配作品的只读跨源线索（仅用于首播自动匹配期参考，不修改任何手动状态）。 */
    suspend fun enrichCrossSourceHints(backend: DanmakuSourceBackend?): Map<String, String> {
        val base = currentCrossSourceHints
        if (CrossSourceHintKeys.BANGUMI_URL in base || backend == null) return base
        val seriesId = currentSeriesId?.takeIf { it.isNotBlank() } ?: return base
        val enriched = withContext(Dispatchers.IO) {
            runSuspendCatching { backend.resolveCrossSourceHints(seriesId) }.getOrDefault(emptyMap())
        }
        if (enriched.isEmpty()) return base
        val merged = base + enriched
        currentCrossSourceHints = merged
        return merged
    }

    /** 首播自动匹配失败时的只读外部线索反救（绝不覆盖手动绑定或显式置空）。 */
    suspend fun rescueFromExternalHints(
        backend: DanmakuSourceBackend,
        externalHints: Map<String, String>,
        expectedEpoch: Long,
        showToast: Boolean,
    ): Boolean {
        if (externalHints.isEmpty() || isManuallyCleared || danmakuEpoch != expectedEpoch) return false
        val signals = identity.currentSignals
        val seasonHint = identity.resolveSeasonHint(signals)
        val episodeHint = identity.resolveEpisodeHint(signals)
        val request = DanmakuAutoMatchRequest(
            fileName = identity.cleanedFileName,
            urlOrPath = session.media.urlOrPath,
            signals = signals,
            seasonHint = seasonHint,
            episodeHint = episodeHint,
            episodeOffsetHint = identity.episodeOffsetHint,
            externalHints = externalHints,
        )
        val rescued = withContext(Dispatchers.IO) {
            val matched = backend.matchFromExternalHints(request).matched ?: return@withContext null
            val fetched = backend.fetchDanmaku(matched.episodeId).getOrDefault(emptyList())
            matched to fetched
        }
        if (rescued != null && rescued.second.isNotEmpty() && danmakuEpoch == expectedEpoch) {
            entries = rescued.second
            currentMatchMethod = rescued.first.matchMethod
            currentSeriesId = rescued.first.seriesId
            currentSeriesTitle = rescued.first.seriesTitle
            matchStatus = DanmakuMatchStatus.Matched(
                method = rescued.first.matchMethod,
                seriesTitle = rescued.first.seriesTitle,
                episodeTitle = rescued.first.episodeTitle,
                count = rescued.second.size,
            )
            if (showToast) {
                session.showToast(
                    session.context.localizedStringOrFallback(
                        R.string.anime_toast_danmaku_matched_reverse,
                        "Danmaku reverse-matched: ${rescued.first.seriesTitle}",
                        rescued.first.seriesTitle,
                    ),
                )
            }
            return true
        }
        return false
    }

    suspend fun finishUnmatchedOutcome(
        settings: AnimePluginSettings,
        backendConfigured: Boolean,
        terminalError: DanmakuMatchStatus?,
        allowAutoManualPrompt: Boolean,
        suppressAutoManualPrompt: Boolean,
        onRequestManualMatchDialog: () -> Unit,
    ) {
        if (isManuallyCleared) return
        matchStatus = terminalError ?: DanmakuMatchStatus.NoMatch
        if (!backendConfigured) return
        when (val st = matchStatus) {
            is DanmakuMatchStatus.RateLimited -> {
                if (settings.danmakuShowMatchToast) {
                    val msg = st.retryAfterSec?.let { sec ->
                        session.context.localizedStringOrFallback(
                            R.string.anime_toast_danmaku_rate_limited_retry,
                            "Danmaku service rate-limited (retry in ~${sec}s)",
                            sec,
                        )
                    } ?: session.context.localizedStringOrFallback(
                        R.string.anime_toast_danmaku_rate_limited,
                        "Danmaku service rate-limited",
                    )
                    session.showToast(msg)
                }
            }
            is DanmakuMatchStatus.AuthError -> {
                if (settings.danmakuShowMatchToast) {
                    session.showToast(
                        session.context.localizedStringOrFallback(
                            R.string.anime_toast_danmaku_auth_failed,
                            "Danmaku authentication failed. Check API credentials in Settings.",
                        ),
                    )
                }
            }
            is DanmakuMatchStatus.NetworkError -> {
                if (settings.danmakuShowMatchToast) {
                    session.showToast(
                        session.context.localizedStringOrFallback(
                            R.string.anime_toast_danmaku_network_error,
                            "Danmaku network error. Try manual match later.",
                        ),
                    )
                }
            }
            else -> {
                if (settings.danmakuShowMatchToast) {
                    session.showToast(
                        session.context.localizedStringOrFallback(
                            R.string.anime_toast_danmaku_no_match,
                            "No danmaku matched automatically",
                        ),
                    )
                }
                if (
                    allowAutoManualPrompt &&
                    settings.danmakuAutoManualMatch &&
                    !session.isTvDevice &&
                    !suppressAutoManualPrompt
                ) {
                    withContext(mainDispatcher) { onRequestManualMatchDialog() }
                }
            }
        }
    }

    fun importLocalXmlFile(path: String) {
        val xmlEpoch = ++danmakuEpoch
        manualDanmakuEpoch++
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching { BiliXmlSource.parse(File(path).readText()) }.getOrDefault(emptyList())
            }
            if (danmakuEpoch != xmlEpoch) return@launch
            if (parsed.isNotEmpty()) {
                entries = parsed
                currentMatchMethod = DanmakuMatchMethod.BILI_XML
                matchStatus = DanmakuMatchStatus.Matched(
                    method = DanmakuMatchMethod.BILI_XML,
                    seriesTitle = File(path).name,
                    episodeTitle = "",
                    count = parsed.size,
                )
                session.showToast(
                    session.context.localizedStringOrFallback(
                        R.string.anime_toast_local_xml_loaded,
                        "Loaded local XML danmaku (${parsed.size})",
                        parsed.size,
                    ),
                )
            } else {
                session.showToast(
                    session.context.localizedStringOrFallback(
                        R.string.anime_toast_local_xml_empty,
                        "No valid danmaku found in XML file",
                    ),
                )
            }
        }
    }

    /** 应用手动弹幕匹配并持久化单集/目录绑定（严格仅作用于弹幕域，不修改评论归属）。 */
    suspend fun applyManualMatchSelection(
        backend: DanmakuSourceBackend,
        selection: DanmakuManualSelection,
    ) {
        val dmEpoch = ++danmakuEpoch
        manualDanmakuEpoch++
        val fetched = withContext(Dispatchers.IO) {
            backend.fetchDanmaku(selection.episodeId).getOrDefault(emptyList())
        }
        if (danmakuEpoch != dmEpoch) return
        entries = fetched
        currentMatchMethod = DanmakuMatchMethod.MANUAL
        currentSeriesId = selection.seriesId
        currentSeriesTitle = selection.seriesTitle
        currentCrossSourceHints = emptyMap()
        matchStatus = DanmakuMatchStatus.Matched(
            method = DanmakuMatchMethod.MANUAL,
            seriesTitle = selection.seriesTitle,
            episodeTitle = selection.episodeTitle,
            count = fetched.size,
        )
        val signals = identity.currentSignals
        val pickedNumericEp = selection.episodeNumber?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val localNumericEp = identity.resolveLocalNumericEpisode(signals)
        val folderCacheKey = identity.folderCacheKey

        withContext(Dispatchers.IO) {
            val primaryKey = identity.resolvePersistentMatchCacheKey()
            val fallbackKey = identity.fallbackMatchCacheKey()
            if (primaryKey != null) {
                manualMatchRepo.save(
                    primaryKey,
                    ManualMatchCacheEntry(
                        episodeId = selection.episodeId,
                        seriesId = selection.seriesId,
                        seriesTitle = selection.seriesTitle,
                        episodeTitle = selection.episodeTitle,
                        updatedAt = System.currentTimeMillis(),
                        providerId = selection.providerId,
                        matchMethod = DanmakuMatchMethod.MANUAL.name,
                        explicitlyEmpty = false,
                    ),
                )
                mediaKeyIndex.link(
                    session.media.mediaKey,
                    matchCacheKey = primaryKey,
                    folderCacheKey = folderCacheKey,
                )
            }
            // 若此前在 fallbackKey 上写过置空记录，顺手清掉防止冲突
            if (fallbackKey != null && fallbackKey != primaryKey) {
                val fb = manualMatchRepo.load(fallbackKey)
                if (fb?.explicitlyEmpty == true) {
                    manualMatchRepo.clear(fallbackKey)
                }
            }
            if (canWriteFolderDanmakuBinding(folderCacheKey, signals, pickedNumericEp, localNumericEp)) {
                manualMatchRepo.saveFolder(
                    folderCacheKey = folderCacheKey!!,
                    binding = FolderDanmakuBinding(
                        seriesId = selection.seriesId,
                        seriesTitle = selection.seriesTitle,
                        providerId = selection.providerId,
                        episodeOffset = localNumericEp!! - pickedNumericEp!!,
                        mediaForm = signals.mediaFormHint.name,
                        sampleFileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot,
                        updatedAtMs = System.currentTimeMillis(),
                        manual = true,
                    ),
                )
            }
        }
        onStateChanged()
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.anime_toast_danmaku_manual_matched,
                "Danmaku matched: ${selection.seriesTitle}",
                selection.seriesTitle,
            ),
        )
    }

    /** 显式将本集设为无弹幕（持久化单集置空标记，清理非手动目录缓存，绝不联动评论）。 */
    suspend fun applyManualClear() {
        val clearEpoch = ++danmakuEpoch
        manualDanmakuEpoch++
        entries = emptyList()
        officialShiftSec = 0.0
        sessionTimeOffsetSec = 0.0
        activeConfig = activeConfig.copy(timeOffsetSec = 0.0)
        currentMatchMethod = DanmakuMatchMethod.MANUAL
        currentSeriesId = null
        currentSeriesTitle = null
        currentCrossSourceHints = emptyMap()
        matchStatus = DanmakuMatchStatus.ClearedByUser
        val folderCacheKey = identity.folderCacheKey
        val providerId = buildBackend()?.providerId ?: DEFAULT_DANMAKU_PROVIDER_ID

        withContext(Dispatchers.IO) {
            val primaryKey = identity.resolvePersistentMatchCacheKey()
            val fallbackKey = identity.fallbackMatchCacheKey()
            val keysToMark = listOfNotNull(primaryKey, fallbackKey).distinct()
            keysToMark.forEach { k ->
                manualMatchRepo.saveExplicitEmpty(k, providerId = providerId)
                mediaKeyIndex.link(
                    session.media.mediaKey,
                    matchCacheKey = k,
                    folderCacheKey = folderCacheKey,
                )
            }
            if (!folderCacheKey.isNullOrBlank()) {
                manualMatchRepo.clearFolderIfAuto(folderCacheKey)
            }
        }
        if (danmakuEpoch == clearEpoch) {
            onStateChanged()
            session.showToast(
                session.context.localizedStringOrFallback(
                    R.string.anime_toast_danmaku_cleared,
                    "Set to no danmaku for this episode",
                ),
            )
        }
    }

    /** 撤销单集置空覆盖并立刻重新执行自动匹配。 */
    suspend fun resetManualClearAndRematch() {
        val resetEpoch = ++danmakuEpoch
        manualDanmakuEpoch = 0L
        currentMatchMethod = null
        currentSeriesId = null
        currentSeriesTitle = null
        currentCrossSourceHints = emptyMap()
        matchStatus = DanmakuMatchStatus.Matching
        onStateChanged()

        withContext(Dispatchers.IO) {
            val keysToClear = listOfNotNull(
                identity.directMatchCacheKey(),
                identity.fallbackMatchCacheKey(),
                identity.resolveMatchCacheKey(),
            ).distinct()
            keysToClear.forEach { manualMatchRepo.clear(it) }
        }
        if (danmakuEpoch != resetEpoch) return
        session.showToast(
            session.context.localizedStringOrFallback(
                R.string.anime_toast_danmaku_reset_auto,
                "Restoring automatic danmaku match…",
            ),
        )
        val backend = buildBackend(activeSettings)
        val outcome = runSidecarAndAutoMatch(activeSettings, backend)
        if (danmakuEpoch == resetEpoch && !outcome.matched && !outcome.suppressedByManualEmpty) {
            finishUnmatchedOutcome(
                settings = activeSettings,
                backendConfigured = backend != null && backend.isConfigured,
                terminalError = outcome.terminalError,
                allowAutoManualPrompt = false,
                suppressAutoManualPrompt = true,
                onRequestManualMatchDialog = {},
            )
        }
        onStateChanged()
    }

    @Composable
    fun VideoOverlayContent(modifier: Modifier) {
        if (!activeSettings.danmakuFeatureEnabled) return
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

    private fun DanmakuBackendError.toUiStatus(): DanmakuMatchStatus = when (this) {
        is DanmakuBackendError.RateLimited -> DanmakuMatchStatus.RateLimited(retryAfterSec)
        is DanmakuBackendError.AuthError -> DanmakuMatchStatus.AuthError(detail)
        is DanmakuBackendError.NetworkError -> DanmakuMatchStatus.NetworkError(detail)
    }

    private fun matchMethodLabel(method: DanmakuMatchMethod): String {
        val ctx = session.context
        return when (method) {
            DanmakuMatchMethod.BANGUMI_DATABASE -> ctx.localizedStringOrFallback(R.string.anime_match_method_bangumi_db, "Bangumi link")
            DanmakuMatchMethod.DANDANPLAY_DATABASE -> ctx.localizedStringOrFallback(R.string.anime_match_method_dandan_db, "Danmaku cache")
            DanmakuMatchMethod.TMDB_DATABASE -> ctx.localizedStringOrFallback(R.string.anime_match_method_tmdb_db, "TMDB database")
            DanmakuMatchMethod.TMDB_PATH -> ctx.localizedStringOrFallback(R.string.anime_match_method_tmdb_path, "TMDB path")
            DanmakuMatchMethod.TMDB_QUICK -> ctx.localizedStringOrFallback(R.string.anime_match_method_tmdb_quick, "TMDB match")
            DanmakuMatchMethod.HASH -> ctx.localizedStringOrFallback(R.string.anime_match_method_hash, "File hash")
            DanmakuMatchMethod.FILENAME_SEARCH -> ctx.localizedStringOrFallback(R.string.anime_match_method_filename, "Filename")
            DanmakuMatchMethod.BILI_XML -> ctx.localizedStringOrFallback(R.string.anime_match_method_local_xml, "Local XML")
            DanmakuMatchMethod.MANUAL -> ctx.localizedStringOrFallback(R.string.anime_match_method_manual, "Manual match")
            DanmakuMatchMethod.NONE -> ctx.localizedStringOrFallback(R.string.anime_match_method_none, "Unrecorded")
        }
    }

    private companion object {
        val SIDECAR_XML_SUFFIXES = listOf("danmaku.xml", "xml")
        const val MAX_SIDECAR_XML_BYTES = 16L * 1024L * 1024L
        val HIGH_CONFIDENCE_METHODS = setOf(
            DanmakuMatchMethod.MANUAL,
            DanmakuMatchMethod.BILI_XML,
            DanmakuMatchMethod.HASH,
        )
        val AUTO_FOLDER_BINDING_METHODS = setOf(
            DanmakuMatchMethod.HASH,
            DanmakuMatchMethod.BANGUMI_DATABASE,
            DanmakuMatchMethod.TMDB_DATABASE,
            DanmakuMatchMethod.TMDB_PATH,
            DanmakuMatchMethod.TMDB_QUICK,
        )
    }
}
