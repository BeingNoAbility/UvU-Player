package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.github.beingnoability.uvuplayer.ext.runtime.runSourceCatching
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

enum class BangumiAttributionSource {
    MANUAL_OVERRIDE,
    MANUAL_EMPTY,
    EXTERNAL_METADATA,
    LOCAL_CACHE,
    DANDAN_BRIDGE,
    BANGUMI_SEARCH,
}

data class StandaloneAttributionRequest(
    val cacheKey: String?,
    val fileName: String,
    val dandanAnimeTitle: String? = null,
    val dandanAnimeId: Long? = null,
    val dandanBangumiUrl: String? = null,
    val episodeHint: Int? = null,
    val seasonHint: Int? = null,
    val externalSubjectId: Long? = null,
    val manualSubjectId: Long? = null,
    val signals: MediaIdentitySignals? = null,
    val folderCacheKey: String? = null,
)

data class StandaloneAttributionResult(
    val subjectId: Long?,
    val episodeId: Long?,
    val episodeSort: Double?,
    val episodeTitle: String?,
    val animeTitle: String?,
    val source: BangumiAttributionSource,
    val conflict: Boolean,
    val candidates: List<BangumiCandidate>,
    val subjectConflict: Boolean = false,
    val episodeConflict: Boolean = false,
)

@Serializable
data class BangumiAttributionCacheEntry(
    val subjectId: Long,
    val animeTitle: String = "",
    val subjectType: Int? = null,
    val manual: Boolean = false,
    val explicitlyEmpty: Boolean = false,
    val updatedAt: Long,
    val expiresAt: Long? = null,
    val episodeId: Long? = null,
    val episodeSort: Double? = null,
    val episodeTitle: String? = null,
)

@Serializable
data class FolderConsensusCacheEntry(
    val subjectId: Long,
    val animeTitle: String = "",
    val mediaForm: String = MediaFormHint.UNKNOWN.name,
    val dandanAnimeId: Long = 0L,
    val sampleFileTitle: String = "",
    val subjectType: Int? = null,
    val manual: Boolean = false,
    val updatedAt: Long,
    val expiresAt: Long? = null,
)

private val BANGUMI_SUBJECT_URL_REGEX = Regex("""(?i)(?:bgm\.tv|bangumi\.tv|chii\.in)/subject/(\d+)""")

/** 从 Dandanplay `bangumiUrl`（如 `https://bangumi.tv/subject/400602`）提取精确 Bangumi subjectId。 */
fun extractBangumiSubjectIdFromUrl(url: String?): Long? {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return BANGUMI_SUBJECT_URL_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
}

class BangumiAttributionCacheRepository(
    private val storage: SourceKeyValueStore = InMemorySourceKeyValueStore(),
    private val nowMillis: () -> Long = ::currentTimeMillis,
) {
    private val key = "bangumi_attribution_cache"
    private val folderKey = "bangumi_folder_consensus_cache"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), BangumiAttributionCacheEntry.serializer())
    private val folderSerializer = MapSerializer(String.serializer(), FolderConsensusCacheEntry.serializer())
    private val mutex = Mutex()

    suspend fun load(cacheKey: String): BangumiAttributionCacheEntry? {
        if (cacheKey.isBlank()) return null
        val entry = loadAll()[cacheKey] ?: return null
        if (isCacheExpired(entry.manual, entry.updatedAt, entry.expiresAt, nowMillis())) {
            clear(cacheKey)
            return null
        }
        return entry
    }

    suspend fun save(
        cacheKey: String,
        subjectId: Long,
        animeTitle: String = "",
        manual: Boolean = false,
        subjectType: Int? = null,
        ttlMillis: Long? = null,
        episodeId: Long? = null,
        episodeSort: Double? = null,
        episodeTitle: String? = null,
    ) {
        if (cacheKey.isBlank() || subjectId <= 0L) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            val existing = map[cacheKey]
            if (existing != null && existing.manual && !manual) return
            val now = nowMillis()
            val effectiveExpiresAt = if (manual) null else now + (ttlMillis ?: DEFAULT_AUTO_TTL_MS)
            map[cacheKey] = BangumiAttributionCacheEntry(
                subjectId = subjectId,
                animeTitle = animeTitle,
                subjectType = subjectType?.takeIf { it > 0 },
                manual = manual,
                updatedAt = now,
                expiresAt = effectiveExpiresAt,
                episodeId = episodeId?.takeIf { it > 0L },
                episodeSort = episodeSort,
                episodeTitle = episodeTitle?.takeIf { it.isNotBlank() },
            )
            val trimmed = if (map.size > MAX_ENTRIES) {
                map.entries.sortedByDescending { it.value.updatedAt }.take(MAX_ENTRIES).associate { it.key to it.value }
            } else {
                map
            }
            storage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun saveExplicitEmpty(cacheKey: String) {
        if (cacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            val now = nowMillis()
            map[cacheKey] = BangumiAttributionCacheEntry(
                subjectId = 0L,
                animeTitle = "",
                subjectType = null,
                manual = true,
                explicitlyEmpty = true,
                updatedAt = now,
                expiresAt = null,
            )
            val trimmed = if (map.size > MAX_ENTRIES) {
                map.entries.sortedByDescending { it.value.updatedAt }.take(MAX_ENTRIES).associate { it.key to it.value }
            } else {
                map
            }
            storage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun clear(cacheKey: String) {
        if (cacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            if (map.remove(cacheKey) != null) {
                storage.putString(key, json.encodeToString(serializer, map))
            }
        }
    }

    suspend fun loadFolder(folderCacheKey: String): FolderConsensusCacheEntry? {
        if (folderCacheKey.isBlank()) return null
        val entry = loadAllFolders()[folderCacheKey] ?: return null
        if (isCacheExpired(entry.manual, entry.updatedAt, entry.expiresAt, nowMillis())) {
            clearFolderIfAuto(folderCacheKey)
            return null
        }
        return entry
    }

    suspend fun saveFolder(
        folderCacheKey: String,
        subjectId: Long,
        animeTitle: String = "",
        mediaForm: MediaFormHint = MediaFormHint.UNKNOWN,
        dandanAnimeId: Long = 0L,
        sampleFileTitle: String = "",
        manual: Boolean = false,
        subjectType: Int? = null,
        ttlMillis: Long? = null,
    ) {
        if (folderCacheKey.isBlank() || subjectId <= 0L) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[folderCacheKey]
            if (existing != null && existing.manual && !manual) return
            val now = nowMillis()
            val effectiveExpiresAt = if (manual) null else now + (ttlMillis ?: DEFAULT_AUTO_TTL_MS)
            map[folderCacheKey] = FolderConsensusCacheEntry(
                subjectId = subjectId,
                animeTitle = animeTitle,
                mediaForm = mediaForm.name,
                dandanAnimeId = dandanAnimeId,
                sampleFileTitle = sampleFileTitle,
                subjectType = subjectType?.takeIf { it > 0 },
                manual = manual,
                updatedAt = now,
                expiresAt = effectiveExpiresAt,
            )
            val trimmed = if (map.size > MAX_FOLDER_ENTRIES) {
                map.entries.sortedByDescending { it.value.updatedAt }.take(MAX_FOLDER_ENTRIES).associate { it.key to it.value }
            } else {
                map
            }
            storage.putString(folderKey, json.encodeToString(folderSerializer, trimmed))
        }
    }

    suspend fun clearFolder(folderCacheKey: String) {
        if (folderCacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            if (map.remove(folderCacheKey) != null) {
                storage.putString(folderKey, json.encodeToString(folderSerializer, map))
            }
        }
    }

    /** 仅删除非手动目录共识（单集删历史时严禁误杀用户手动目录绑定）。 */
    suspend fun clearFolderIfAuto(folderCacheKey: String) {
        if (folderCacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[folderCacheKey] ?: return
            if (existing.manual) return
            map.remove(folderCacheKey)
            storage.putString(folderKey, json.encodeToString(folderSerializer, map))
        }
    }

    suspend fun clearAll() {
        mutex.withLock {
            storage.remove(key)
            storage.remove(folderKey)
        }
    }

    private suspend fun loadAll(): Map<String, BangumiAttributionCacheEntry> {
        val raw = storage.getString(key) ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    private suspend fun loadAllFolders(): Map<String, FolderConsensusCacheEntry> {
        val raw = storage.getString(folderKey) ?: return emptyMap()
        return runCatching { json.decodeFromString(folderSerializer, raw) }.getOrDefault(emptyMap())
    }

    companion object {
        private const val MAX_ENTRIES = 300
        private const val MAX_FOLDER_ENTRIES = 200
        const val DEFAULT_AUTO_TTL_MS = 14L * 24L * 60L * 60L * 1_000L
        const val SHORT_AUTO_TTL_MS = 24L * 60L * 60L * 1_000L
        private const val EPOCH_2020_MS = 1_577_836_800_000L

        internal fun isCacheExpired(
            manual: Boolean,
            updatedAtMs: Long,
            expiresAtMs: Long?,
            nowMs: Long,
        ): Boolean {
            if (manual) return false
            if (expiresAtMs != null) return nowMs > expiresAtMs
            return updatedAtMs > EPOCH_2020_MS && nowMs - updatedAtMs > DEFAULT_AUTO_TTL_MS
        }
    }
}

/**
 * 结构化独立 Bangumi 归因引擎：
 * 1) Tier-1 确定性锚点：单集手动覆盖 → 安全作用域目录共识缓存（含形态/标题/集号溢出护栏）→ 外部元数据 ID → Dandanplay `bangumiUrl` 精确直桥
 * 2) 有界多查询（<=3 次，总预算 <=8 次 Bangumi 请求，遇 429 熔断短冷却）+ 服务端 `filter.type`
 * 3) 6 维复合置信度评分（繁简折叠、篇章副标题、季标/最终季、platform 形态与同目录容量、年份、温和热度平局打破、低置信度拒绑）
 * 4) 官方 `/v0/subjects/{id}/subjects` 续集关系图游走（<=4 跳，GATEWAY 模式优雅跳过）+ Top-2 并发 `/episodes` 核验
 * 5) 三段精准集号坐标映射（精确 `ep` → 精确累计 `sort` → 同目录相对序号归一化 + 单集剧场版兜底）
 */
class StandaloneBangumiAttributionResolver(
    private val catalog: BangumiCatalog,
    private val commentProvider: BangumiCommentProviderContract? = null,
    private val cacheRepository: BangumiAttributionCacheRepository = BangumiAttributionCacheRepository(),
) {
    private class HttpBudget(private val maxCalls: Int = MAX_HTTP_BUDGET) {
        var used: Int = 0
            private set
        var rateLimited: Boolean = false
            private set

        fun canSpend(): Boolean = !rateLimited && used < maxCalls

        fun spend(): Boolean {
            if (!canSpend()) return false
            used++
            return true
        }

        fun markRateLimitedIfNeeded(t: Throwable?) {
            if (t is BangumiRateLimitException ||
                (t is BangumiGatewayHttpException && t.statusCode == 429) ||
                (t is BangumiCommentApiException && t.statusCode == 429)
            ) {
                rateLimited = true
            }
        }
    }

    suspend fun resolve(request: StandaloneAttributionRequest): StandaloneAttributionResult {
        val budget = HttpBudget()
        val signals = request.signals
        val siblingMinEp = signals?.siblingMinEpisode
        val fileSpecial = if (signals == null) EpisodeNumberExtractor.extractSpecialInfo(request.fileName) else null
        val isSpecial = signals?.isSpecial ?: (fileSpecial != null)
        val specialIndex = if (signals != null) signals.specialIndex else fileSpecial?.index
        val episodeDecimalHint = if (isSpecial) {
            null
        } else {
            signals?.episodeDecimalHint ?: EpisodeNumberExtractor.extractFractionalEpisode(request.fileName)
        }
        val rawEpisodeNumber = if (isSpecial || episodeDecimalHint != null) {
            null
        } else {
            (request.episodeHint ?: signals?.episodeHint ?: EpisodeNumberExtractor.extractEpisode(request.fileName))
                ?.takeIf { it >= 0 }
        }
        val allowZero = rawEpisodeNumber == 0
        val episodeNumber = rawEpisodeNumber?.takeIf { it > 0 }
        val episodeQueryNumber = rawEpisodeNumber
        val fallbackSortValue = episodeDecimalHint ?: rawEpisodeNumber?.toDouble()
        val targetSeason = request.seasonHint?.takeIf { it > 0 }
            ?: signals?.seasonHint?.takeIf { it > 0 }
            ?: request.dandanAnimeTitle?.let(MediaIdentityParser::extractExplicitSeason)
            ?: EpisodeNumberExtractor.extractSeason(request.fileName)

        // 1. 手动覆盖最高优先级
        request.manualSubjectId?.takeIf { it > 0L }?.let { manualId ->
            val subject = if (budget.spend()) {
                runSourceCatching { catalog.getSubject(manualId) }.also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }.getOrNull()
            } else null
            val (mapped, epConflict) = resolveEpisode(
                subjectId = manualId,
                episodeNumber = episodeQueryNumber,
                siblingMinEpisode = siblingMinEp,
                budget = budget,
                allowZero = allowZero,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )
            request.cacheKey?.let { key ->
                cacheRepository.save(key, manualId, subject?.title.orEmpty(), manual = true, subjectType = subject?.type)
            }
            if (canWriteFolderCache(request.folderCacheKey, signals, inferMediaForm(subject, signals), manual = true)) {
                cacheRepository.saveFolder(
                    folderCacheKey = request.folderCacheKey!!,
                    subjectId = manualId,
                    animeTitle = subject?.title.orEmpty(),
                    mediaForm = inferMediaForm(subject, signals),
                    dandanAnimeId = request.dandanAnimeId ?: 0L,
                    sampleFileTitle = extractSampleFileTitle(signals),
                    manual = true,
                    subjectType = subject?.type,
                )
            }
            return StandaloneAttributionResult(
                subjectId = manualId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = subject?.title ?: request.dandanAnimeTitle,
                source = BangumiAttributionSource.MANUAL_OVERRIDE,
                conflict = epConflict,
                candidates = listOfNotNull(subject),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }

        val cached = request.cacheKey?.takeIf { it.isNotBlank() }?.let { cacheRepository.load(it) }
        // Tier 1（单集用户手动显式置空）最高优先级：零网络请求直接返回空归属，绝不被外部元数据或目录共识覆盖
        if (cached != null && cached.manual && cached.explicitlyEmpty) {
            return StandaloneAttributionResult(
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                animeTitle = null,
                source = BangumiAttributionSource.MANUAL_EMPTY,
                conflict = false,
                candidates = emptyList(),
            )
        }
        // Tier 1（单集用户手动缓存绑定）优先于外部插件元数据
        if (cached != null && cached.manual && cached.subjectId > 0L) {
            val pinnedEpId = cached.episodeId?.takeIf { it > 0L }
            if (pinnedEpId != null) {
                return StandaloneAttributionResult(
                    subjectId = cached.subjectId,
                    episodeId = pinnedEpId,
                    episodeSort = cached.episodeSort ?: fallbackSortValue,
                    episodeTitle = cached.episodeTitle,
                    animeTitle = cached.animeTitle.ifBlank { request.dandanAnimeTitle },
                    source = BangumiAttributionSource.LOCAL_CACHE,
                    conflict = false,
                    candidates = emptyList(),
                )
            }
            val (mapped, epConflict) = resolveEpisode(
                subjectId = cached.subjectId,
                episodeNumber = episodeQueryNumber,
                siblingMinEpisode = siblingMinEp,
                budget = budget,
                allowZero = allowZero,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )
            return StandaloneAttributionResult(
                subjectId = cached.subjectId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = cached.animeTitle.ifBlank { request.dandanAnimeTitle },
                source = BangumiAttributionSource.LOCAL_CACHE,
                conflict = epConflict,
                candidates = emptyList(),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }

        // Tier 2（外部插件元数据 ID）：绝不写入 manual=true 强制锁定缓存
        request.externalSubjectId?.takeIf { it > 0L }?.let { externalId ->
            val subject = if (budget.spend()) {
                runSourceCatching { catalog.getSubject(externalId) }.also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }.getOrNull()
            } else null
            val (mapped, epConflict) = resolveEpisode(
                subjectId = externalId,
                episodeNumber = episodeQueryNumber,
                siblingMinEpisode = siblingMinEp,
                budget = budget,
                allowZero = allowZero,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )
            return StandaloneAttributionResult(
                subjectId = externalId,
                episodeId = mapped?.id,
                episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                episodeTitle = mapped?.title,
                animeTitle = subject?.title ?: request.dandanAnimeTitle,
                source = BangumiAttributionSource.EXTERNAL_METADATA,
                conflict = epConflict,
                candidates = listOfNotNull(subject),
                subjectConflict = false,
                episodeConflict = epConflict,
            )
        }

        val allowedTypes = signals?.categoryHint?.primaryBangumiTypes() ?: listOf(BANGUMI_ANIME_TYPE)

        // Tier 3（单集本地自动缓存，零 HTTP 严格类型一致性检查）
        if (cached != null && cached.subjectId > 0L) {
            val cacheKey = request.cacheKey
            val cacheCompatible = isAutoCacheTypeCompatible(
                cachedSubjectType = cached.subjectType,
                allowedTypes = allowedTypes,
                onEvict = {
                    if (!cacheKey.isNullOrBlank()) cacheRepository.clear(cacheKey)
                },
            )
            if (cacheCompatible) {
                val (mapped, epConflict) = resolveEpisode(
                    subjectId = cached.subjectId,
                    episodeNumber = episodeQueryNumber,
                    siblingMinEpisode = siblingMinEp,
                    budget = budget,
                    allowZero = allowZero,
                    isSpecial = isSpecial,
                    specialIndex = specialIndex,
                    episodeDecimalHint = episodeDecimalHint,
                )
                return StandaloneAttributionResult(
                    subjectId = cached.subjectId,
                    episodeId = mapped?.id,
                    episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                    episodeTitle = mapped?.title,
                    animeTitle = cached.animeTitle.ifBlank { request.dandanAnimeTitle },
                    source = BangumiAttributionSource.LOCAL_CACHE,
                    conflict = epConflict,
                    candidates = emptyList(),
                    subjectConflict = false,
                    episodeConflict = epConflict,
                )
            }
        }

        // Tier 4（安全作用域目录共识缓存：严格护栏防异构/形态冲突/跨季溢出/错类旧缓存）
        if (!request.folderCacheKey.isNullOrBlank() && signals != null && !signals.isGenericFolder && !signals.isHeterogeneousFolder) {
            val folderCached = cacheRepository.loadFolder(request.folderCacheKey)
            if (folderCached != null && folderCached.subjectId > 0L && shouldUseFolderConsensusEntry(folderCached, signals)) {
                val folderCompatible = folderCached.manual || isAutoCacheTypeCompatible(
                    cachedSubjectType = folderCached.subjectType,
                    allowedTypes = allowedTypes,
                    onEvict = { cacheRepository.clearFolder(request.folderCacheKey) },
                )
                if (folderCompatible) {
                    val (mapped, epConflict) = resolveEpisode(
                        subjectId = folderCached.subjectId,
                        episodeNumber = episodeQueryNumber,
                        siblingMinEpisode = siblingMinEp,
                        budget = budget,
                        allowZero = allowZero,
                        isSpecial = isSpecial,
                        specialIndex = specialIndex,
                        episodeDecimalHint = episodeDecimalHint,
                    )
                    if (mapped != null || episodeNumber == null || commentProvider == null) {
                        return StandaloneAttributionResult(
                            subjectId = folderCached.subjectId,
                            episodeId = mapped?.id,
                            episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                            episodeTitle = mapped?.title,
                            animeTitle = folderCached.animeTitle.ifBlank { request.dandanAnimeTitle },
                            source = BangumiAttributionSource.LOCAL_CACHE,
                            conflict = epConflict,
                            candidates = emptyList(),
                            subjectConflict = false,
                            episodeConflict = epConflict,
                        )
                    }
                    // 集号超出缓存条目范围（如合并多季目录）：尝试沿 /subjects 续集游走接续
                    val walked = walkSequelsForEpisode(folderCached.subjectId, episodeNumber, siblingMinEp, signals.mediaFormHint, budget)
                    if (walked != null) {
                        val (walkedSubject, walkedEp) = walked
                        request.cacheKey?.let { key ->
                            cacheRepository.save(
                                key,
                                walkedSubject.subjectId,
                                walkedSubject.title,
                                manual = false,
                                subjectType = walkedSubject.type,
                                ttlMillis = computeAutoCacheTtlMillis(walkedSubject.date, conflict = false),
                            )
                        }
                        return StandaloneAttributionResult(
                            subjectId = walkedSubject.subjectId,
                            episodeId = walkedEp.id,
                            episodeSort = walkedEp.episodeNumber ?: walkedEp.sort,
                            episodeTitle = walkedEp.title,
                            animeTitle = walkedSubject.title,
                            source = BangumiAttributionSource.LOCAL_CACHE,
                            conflict = false,
                            candidates = listOf(walkedSubject),
                        )
                    }
                }
            }
        }

        // Tier 5（外部跨源只读线索提供的 Bangumi 条目 URL 精确直桥，如 https://bangumi.tv/subject/400602）
        val dandanBangumiUrl = request.dandanBangumiUrl
        var dandanTitle = request.dandanAnimeTitle?.trim()?.takeIf { it.isNotEmpty() }
        val bridgedSubjectId = extractBangumiSubjectIdFromUrl(dandanBangumiUrl)
        if (bridgedSubjectId != null) {
            val subject = if (budget.spend()) {
                runSourceCatching { catalog.getSubject(bridgedSubjectId) }.also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }.getOrNull()
            } else null
            // 强类型护栏：电视剧(type=6)目录绝不误桥接至弹弹play 动画条目(type=2)或未证实类型的直桥 ID
            val bridgeTypeMismatch = if (BANGUMI_ANIME_TYPE !in allowedTypes) {
                subject?.type == null || subject.type !in allowedTypes
            } else {
                subject?.type != null && subject.type !in allowedTypes
            }
            if (bridgeTypeMismatch) {
                dandanTitle = null
            } else {
                val (mapped, epConflict) = resolveEpisode(
                    subjectId = bridgedSubjectId,
                    episodeNumber = episodeQueryNumber,
                    siblingMinEpisode = siblingMinEp,
                    budget = budget,
                    allowZero = allowZero,
                    isSpecial = isSpecial,
                    specialIndex = specialIndex,
                    episodeDecimalHint = episodeDecimalHint,
                )
                val resolvedTitle = subject?.title ?: dandanTitle
                val autoTtl = computeAutoCacheTtlMillis(subject?.date, conflict = epConflict)
                request.cacheKey?.let { key ->
                    cacheRepository.save(key, bridgedSubjectId, resolvedTitle.orEmpty(), manual = false, subjectType = subject?.type, ttlMillis = autoTtl)
                }
                if (canWriteFolderCache(request.folderCacheKey, signals, inferMediaForm(subject, signals), manual = false)) {
                    cacheRepository.saveFolder(
                        folderCacheKey = request.folderCacheKey!!,
                        subjectId = bridgedSubjectId,
                        animeTitle = resolvedTitle.orEmpty(),
                        mediaForm = inferMediaForm(subject, signals),
                        dandanAnimeId = request.dandanAnimeId ?: 0L,
                        sampleFileTitle = extractSampleFileTitle(signals),
                        manual = false,
                        subjectType = subject?.type,
                        ttlMillis = autoTtl,
                    )
                }
                return StandaloneAttributionResult(
                    subjectId = bridgedSubjectId,
                    episodeId = mapped?.id,
                    episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
                    episodeTitle = mapped?.title,
                    animeTitle = resolvedTitle,
                    source = BangumiAttributionSource.DANDAN_BRIDGE,
                    conflict = epConflict,
                    candidates = listOfNotNull(subject),
                    subjectConflict = false,
                    episodeConflict = epConflict,
                )
            }
        }

        // Stage 3：有界多查询检索（<=3 次，前置过滤相机/录屏/纯数字噪音名避免无意义搜索，高分早停）
        val searchQueries = buildList {
            dandanTitle?.let(::add)
            signals?.queryCandidates?.forEach(::add)
            if (isEmpty()) {
                MediaIdentityParser.cleanSearchKeyword(request.fileName).takeIf { it.isNotBlank() }?.let(::add)
            }
        }.map(String::trim)
            .filter { it.isNotEmpty() && !isNoiseVideoQuery(it) }
            .distinct()
            .take(MAX_SEARCH_QUERIES)

        if (searchQueries.isEmpty()) {
            return StandaloneAttributionResult(
                subjectId = null,
                episodeId = null,
                episodeSort = episodeNumber?.toDouble(),
                episodeTitle = null,
                animeTitle = null,
                source = BangumiAttributionSource.BANGUMI_SEARCH,
                conflict = false,
                candidates = emptyList(),
            )
        }

        val mergedById = linkedMapOf<Long, BangumiCandidate>()
        val primaryQuery = searchQueries.first()
        var bestSelection = SelectionResult(null, conflict = false)

        for (query in searchQueries) {
            if (!budget.spend()) break
            val res = runSourceCatching { catalog.search(query, limit = 20, types = allowedTypes) }
            budget.markRateLimitedIfNeeded(res.exceptionOrNull())
            val found = res.getOrDefault(emptyList())
                .filter { it.subjectId > 0L && (it.type == null || it.type in allowedTypes) }
            for (cand in found) {
                mergedById.putIfAbsent(cand.subjectId, cand)
            }
            if (mergedById.isNotEmpty()) {
                val probe = disambiguateCandidates(
                    candidates = mergedById.values.toList(),
                    queryTitle = primaryQuery,
                    targetSeason = targetSeason,
                    episodeNumber = episodeNumber,
                    signals = signals,
                    allowedTypes = allowedTypes,
                )
                bestSelection = probe
                if (probe.chosen != null && !probe.conflict && probe.topScore >= EARLY_STOP_SCORE && probe.margin >= EARLY_STOP_MARGIN) {
                    break
                }
            }
        }

        // AUTO 目录若动画无果且非网关模式，尝试 type=6 真人剧兜底 1 次
        if (mergedById.isEmpty() && signals != null && allowedTypes == listOf(BANGUMI_ANIME_TYPE) &&
            signals.categoryHint == io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint.AUTO &&
            catalog.supportsRelatedSubjects && budget.spend()
        ) {
            val realRes = runSourceCatching { catalog.search(primaryQuery, limit = 10, types = listOf(BANGUMI_REAL_TYPE)) }
            budget.markRateLimitedIfNeeded(realRes.exceptionOrNull())
            realRes.getOrDefault(emptyList())
                .filter { it.subjectId > 0L && it.type == BANGUMI_REAL_TYPE }
                .forEach { mergedById.putIfAbsent(it.subjectId, it) }
            if (mergedById.isNotEmpty()) {
                bestSelection = disambiguateCandidates(
                    candidates = mergedById.values.toList(),
                    queryTitle = primaryQuery,
                    targetSeason = targetSeason,
                    episodeNumber = episodeNumber,
                    signals = signals,
                    allowedTypes = listOf(BANGUMI_REAL_TYPE),
                )
            }
        }

        val allCandidates = mergedById.values.toList()
        var chosen = bestSelection.chosen
        var conflict = bestSelection.conflict

        // Top-2 并发 /episodes 集号核验（仅当分差 < 60 且 ep >= 15）
        var preloadedEpisodes: Pair<Long, List<BangumiEpisodeRef>>? = null
        if (chosen != null && commentProvider != null && episodeNumber != null && episodeNumber >= 15 &&
            bestSelection.rankedTopTwo.size == 2 && bestSelection.margin < 60 && budget.canSpend()
        ) {
            val c1 = bestSelection.rankedTopTwo[0]
            val c2 = bestSelection.rankedTopTwo[1]
            if (budget.spend() && budget.spend()) {
                val (r1, r2) = coroutineScope {
                    val d1 = async { runSourceCatching { commentProvider.resolveEpisodes(c1.subjectId) } }
                    val d2 = async { runSourceCatching { commentProvider.resolveEpisodes(c2.subjectId) } }
                    d1.await() to d2.await()
                }
                budget.markRateLimitedIfNeeded(r1.exceptionOrNull())
                budget.markRateLimitedIfNeeded(r2.exceptionOrNull())
                val eps1 = r1.getOrDefault(emptyList())
                val eps2 = r2.getOrDefault(emptyList())
                val m1 = resolveEpisodeFromList(eps1, episodeNumber, allowCumulativeSortFallback = true, siblingMinEpisode = siblingMinEp).first
                val m2 = resolveEpisodeFromList(eps2, episodeNumber, allowCumulativeSortFallback = true, siblingMinEpisode = siblingMinEp).first
                if (m1 != null && m2 == null) {
                    chosen = c1
                    conflict = false
                    preloadedEpisodes = c1.subjectId to eps1
                } else if (m2 != null && m1 == null) {
                    chosen = c2
                    conflict = false
                    preloadedEpisodes = c2.subjectId to eps2
                }
            }
        }

        // 场景 A：季号 > 1 仍落回 S1 时沿 /v0/subjects/{id}/subjects 续集游走
        if (chosen != null && catalog.supportsRelatedSubjects && targetSeason != null && targetSeason > 1) {
            val chosenSeason = extractCandidateSeason(chosen) ?: 1
            if (chosenSeason < targetSeason) {
                val hops = (targetSeason - chosenSeason).coerceAtMost(MAX_SEQUEL_HOPS)
                val walked = walkSequelsByHops(chosen.subjectId, hops, signals?.mediaFormHint ?: MediaFormHint.UNKNOWN, budget)
                if (walked != null) {
                    chosen = walked
                    conflict = false
                    preloadedEpisodes = null
                }
            }
        }

        var (mapped, epConflict) = when {
            chosen == null || conflict -> null to false
            preloadedEpisodes != null && preloadedEpisodes.first == chosen.subjectId ->
                resolveEpisodeFromList(
                    episodes = preloadedEpisodes.second,
                    episodeNumber = episodeQueryNumber,
                    allowCumulativeSortFallback = true,
                    siblingMinEpisode = siblingMinEp,
                    allowZero = allowZero,
                    isSpecial = isSpecial,
                    specialIndex = specialIndex,
                    episodeDecimalHint = episodeDecimalHint,
                )
            else -> resolveEpisode(
                subjectId = chosen.subjectId,
                episodeNumber = episodeQueryNumber,
                siblingMinEpisode = siblingMinEp,
                budget = budget,
                allowZero = allowZero,
                isSpecial = isSpecial,
                specialIndex = specialIndex,
                episodeDecimalHint = episodeDecimalHint,
            )
        }

        // 场景 B：集号溢出当前季条目时沿 /v0/subjects/{id}/subjects 续集游走并核验 /episodes
        if (chosen != null && !conflict && mapped == null && episodeNumber != null && episodeNumber > 1 && !isSpecial && episodeDecimalHint == null && catalog.supportsRelatedSubjects) {
            val walked = walkSequelsForEpisode(chosen.subjectId, episodeNumber, siblingMinEp, signals?.mediaFormHint ?: MediaFormHint.UNKNOWN, budget)
            if (walked != null) {
                chosen = walked.first
                mapped = walked.second
                conflict = false
                epConflict = false
            }
        }

        val source = if (dandanTitle != null) {
            BangumiAttributionSource.DANDAN_BRIDGE
        } else {
            BangumiAttributionSource.BANGUMI_SEARCH
        }
        if (chosen != null && !conflict) {
            val autoTtl = computeAutoCacheTtlMillis(chosen.date, conflict = conflict || epConflict)
            request.cacheKey?.let { key ->
                cacheRepository.save(key, chosen.subjectId, chosen.title, manual = false, subjectType = chosen.type, ttlMillis = autoTtl)
            }
            if (canWriteFolderCache(request.folderCacheKey, signals, inferMediaForm(chosen, signals), manual = false)) {
                cacheRepository.saveFolder(
                    folderCacheKey = request.folderCacheKey!!,
                    subjectId = chosen.subjectId,
                    animeTitle = chosen.title,
                    mediaForm = inferMediaForm(chosen, signals),
                    dandanAnimeId = request.dandanAnimeId ?: 0L,
                    sampleFileTitle = extractSampleFileTitle(signals),
                    manual = false,
                    subjectType = chosen.type,
                    ttlMillis = autoTtl,
                )
            }
        }
        return StandaloneAttributionResult(
            subjectId = chosen?.subjectId,
            episodeId = mapped?.id,
            episodeSort = mapped?.episodeNumber ?: mapped?.sort ?: fallbackSortValue,
            episodeTitle = mapped?.title,
            animeTitle = chosen?.title ?: if (chosen != null) primaryQuery else null,
            source = source,
            conflict = conflict || epConflict,
            candidates = allCandidates,
            subjectConflict = conflict,
            episodeConflict = epConflict,
        )
    }

    suspend fun saveManualOverride(cacheKey: String, subjectId: Long, animeTitle: String = "") {
        cacheRepository.save(cacheKey, subjectId, animeTitle, manual = true)
    }

    /** 校验非手动自动缓存条目与当前目录 `allowedTypes` 的类型一致性（零网络回填，不匹配或缺失类型立即驱逐）。 */
    private suspend fun isAutoCacheTypeCompatible(
        cachedSubjectType: Int?,
        allowedTypes: List<Int>,
        onEvict: suspend () -> Unit,
    ): Boolean {
        if (cachedSubjectType != null && cachedSubjectType > 0 && cachedSubjectType in allowedTypes) {
            return true
        }
        onEvict()
        return false
    }

    suspend fun clearCache(cacheKey: String) {
        cacheRepository.clear(cacheKey)
    }

    private suspend fun resolveEpisode(
        subjectId: Long,
        episodeNumber: Int?,
        siblingMinEpisode: Int?,
        budget: HttpBudget,
        allowZero: Boolean = false,
        isSpecial: Boolean = false,
        specialIndex: Int? = null,
        episodeDecimalHint: Double? = null,
    ): Pair<BangumiEpisodeRef?, Boolean> {
        if (commentProvider == null) return null to false
        if (!budget.spend()) return null to false
        val res = runSourceCatching { commentProvider.resolveEpisodes(subjectId) }
        budget.markRateLimitedIfNeeded(res.exceptionOrNull())
        val episodes = res.getOrNull().orEmpty()
        return resolveEpisodeFromList(
            episodes = episodes,
            episodeNumber = episodeNumber,
            allowCumulativeSortFallback = true,
            siblingMinEpisode = siblingMinEpisode,
            allowZero = allowZero,
            isSpecial = isSpecial,
            specialIndex = specialIndex,
            episodeDecimalHint = episodeDecimalHint,
        )
    }

    private suspend fun walkSequelsByHops(
        startSubjectId: Long,
        hops: Int,
        formHint: MediaFormHint,
        budget: HttpBudget,
    ): BangumiCandidate? {
        var currentId = startSubjectId
        val visited = hashSetOf(startSubjectId)
        var lastCandidate: BangumiCandidate? = null
        repeat(hops.coerceIn(1, MAX_SEQUEL_HOPS)) {
            if (!budget.spend()) return lastCandidate
            val related = runSourceCatching { catalog.getRelatedSubjects(currentId) }
                .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
                .getOrDefault(emptyList())
            val next = pickBestSequel(related, visited, formHint) ?: return lastCandidate
            visited += next.id
            currentId = next.id
            val fetchedSubject = if (budget.spend()) {
                runSourceCatching { catalog.getSubject(next.id) }
                    .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
                    .getOrNull()
            } else {
                null
            }
            lastCandidate = fetchedSubject ?: BangumiCandidate(
                    subjectId = next.id,
                    title = next.displayTitle,
                    originalTitle = next.name.takeIf { it.isNotBlank() && it != next.nameCn },
                    type = next.type,
                    sources = setOf(BangumiCandidateSource.SEQUEL_GRAPH),
                )
        }
        return lastCandidate
    }

    private suspend fun walkSequelsForEpisode(
        startSubjectId: Long,
        episodeNumber: Int,
        siblingMinEpisode: Int?,
        formHint: MediaFormHint,
        budget: HttpBudget,
    ): Pair<BangumiCandidate, BangumiEpisodeRef>? {
        if (!catalog.supportsRelatedSubjects || commentProvider == null) return null
        var currentId = startSubjectId
        val visited = hashSetOf(startSubjectId)
        repeat(MAX_SEQUEL_HOPS) {
            if (!budget.spend()) return null
            val related = runSourceCatching { catalog.getRelatedSubjects(currentId) }
                .also { budget.markRateLimitedIfNeeded(it.exceptionOrNull()) }
                .getOrDefault(emptyList())
            val next = pickBestSequel(related, visited, formHint) ?: return null
            visited += next.id
            currentId = next.id
            val (mapped, _) = resolveEpisode(next.id, episodeNumber, siblingMinEpisode, budget)
            if (mapped != null) {
                val cand = BangumiCandidate(
                    subjectId = next.id,
                    title = next.displayTitle,
                    originalTitle = next.name.takeIf { it.isNotBlank() && it != next.nameCn },
                    type = next.type,
                    sources = setOf(BangumiCandidateSource.SEQUEL_GRAPH),
                )
                return cand to mapped
            }
        }
        return null
    }

    private fun pickBestSequel(
        related: List<BangumiRelatedSubject>,
        visited: Set<Long>,
        formHint: MediaFormHint,
    ): BangumiRelatedSubject? {
        val sequels = related
            .filter { it.relation == "续集" && it.id > 0L && it.id !in visited }
            .sortedWith(
                compareBy<BangumiRelatedSubject> { it.date.isNullOrBlank() }
                    .thenBy { it.date.orEmpty() }
                    .thenBy { it.id },
            )
        if (sequels.isEmpty()) return null
        if (sequels.size == 1) return sequels.single()
        val wantMovie = formHint == MediaFormHint.MOVIE
        return sequels.firstOrNull { item ->
            val isMovieTitle = item.displayTitle.contains("剧场版") || item.name.contains("劇場版") || item.name.contains("Movie", ignoreCase = true)
            isMovieTitle == wantMovie
        } ?: sequels.first()
    }

    private fun canWriteFolderCache(
        folderCacheKey: String?,
        signals: MediaIdentitySignals?,
        mediaForm: MediaFormHint,
        manual: Boolean,
    ): Boolean {
        if (folderCacheKey.isNullOrBlank() || signals == null) return false
        if (signals.isGenericFolder || signals.isHeterogeneousFolder) return false
        if (manual) return !signals.isSpecial
        if (signals.isSpecial) return false
        if (mediaForm == MediaFormHint.MOVIE || signals.mediaFormHint == MediaFormHint.MOVIE) return false
        return signals.regularSiblingCount >= 2 && signals.episodeHint != null
    }

    private fun shouldUseFolderConsensusEntry(
        entry: FolderConsensusCacheEntry,
        signals: MediaIdentitySignals,
    ): Boolean {
        val cachedForm = runCatching { MediaFormHint.valueOf(entry.mediaForm) }.getOrDefault(MediaFormHint.UNKNOWN)
        val curForm = signals.mediaFormHint
        if (cachedForm == MediaFormHint.TV && curForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP)) {
            return false
        }
        if (cachedForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {
            return false
        }
        if (cachedForm == MediaFormHint.MOVIE && signals.episodeHint != null && signals.regularSiblingCount >= 3) {
            return false
        }
        // 若当前文件名本身含明确片名（非裸 01.mkv），校验其与缓存条目/目录根名/样本文件名一致；
        // 允许中文目录/中文条目命中罗马音或英文发布组文件名（如 鬼灭之刃/Kimetsu no Yaiba），同时拦截同文字体系的异质片名冲突。
        val fileOnlySignals = MediaIdentityParser.parse(signals.fileName)
        val fileTitle = fileOnlySignals.seriesRoot
        if (fileTitle.isNotBlank()) {
            val overlapCached = hasTitleOverlap(fileTitle, entry.animeTitle)
            val overlapRoot = hasTitleOverlap(fileTitle, signals.seriesRoot)
            val overlapSample = entry.sampleFileTitle.isNotBlank() && hasTitleOverlap(fileTitle, entry.sampleFileTitle)
            if (!overlapCached && !overlapRoot && !overlapSample) {
                val fileIsPureLatin = isPureLatinTitle(fileTitle)
                val sameScriptConflict = if (fileIsPureLatin) {
                    (entry.sampleFileTitle.isNotBlank() && isPureLatinTitle(entry.sampleFileTitle)) ||
                        (entry.animeTitle.isNotBlank() && isPureLatinTitle(entry.animeTitle)) ||
                        (signals.seriesRoot.isNotBlank() && isPureLatinTitle(signals.seriesRoot))
                } else {
                    true
                }
                if (sameScriptConflict) return false
            }
        }
        return true
    }

    private fun extractSampleFileTitle(signals: MediaIdentitySignals?): String {
        val fileName = signals?.fileName?.takeIf { it.isNotBlank() } ?: return ""
        return MediaIdentityParser.parse(fileName).seriesRoot
    }

    private fun isPureLatinTitle(raw: String): Boolean {
        val norm = normalizeTitle(raw)
        return norm.isNotEmpty() && norm.all { it in 'a'..'z' || it in '0'..'9' }
    }

    private fun inferMediaForm(subject: BangumiCandidate?, signals: MediaIdentitySignals?): MediaFormHint {
        val platform = subject?.platform?.trim().orEmpty()
        return when {
            platform in MOVIE_PLATFORMS -> MediaFormHint.MOVIE
            platform == "OVA" -> MediaFormHint.OVA
            platform in TV_SERIES_PLATFORMS -> MediaFormHint.TV
            signals != null && signals.mediaFormHint != MediaFormHint.UNKNOWN -> signals.mediaFormHint
            else -> MediaFormHint.UNKNOWN
        }
    }

    companion object {
        private const val BANGUMI_ANIME_TYPE = 2
        private const val BANGUMI_REAL_TYPE = 6
        private const val MAX_HTTP_BUDGET = 8
        private const val MAX_SEARCH_QUERIES = 3
        private const val MAX_SEQUEL_HOPS = 4
        private const val EARLY_STOP_SCORE = 130
        private const val EARLY_STOP_MARGIN = 40

        internal fun resolveEpisodeFromList(
            episodes: List<BangumiEpisodeRef>,
            episodeNumber: Int?,
            allowCumulativeSortFallback: Boolean = false,
            siblingMinEpisode: Int? = null,
            allowZero: Boolean = false,
            isSpecial: Boolean = false,
            specialIndex: Int? = null,
            episodeDecimalHint: Double? = null,
        ): Pair<BangumiEpisodeRef?, Boolean> {
            if (isSpecial) {
                return when (
                    val mapping = mapBangumiEpisode(
                        localEpisodeNumber = 0L,
                        remoteEpisodes = episodes,
                        isSpecial = true,
                        specialIndex = specialIndex,
                    )
                ) {
                    is BangumiEpisodeMapping.Mapped -> mapping.episode to false
                    is BangumiEpisodeMapping.Conflict -> null to true
                    else -> null to false
                }
            }
            if (episodeDecimalHint != null) {
                return when (
                    val mapping = mapBangumiEpisode(
                        localEpisodeNumber = 0L,
                        remoteEpisodes = episodes,
                        episodeDecimalHint = episodeDecimalHint,
                    )
                ) {
                    is BangumiEpisodeMapping.Mapped -> mapping.episode to false
                    is BangumiEpisodeMapping.Conflict -> null to true
                    else -> null to false
                }
            }
            if (episodeNumber == null) {
                return episodes.firstOrNull { it.id > 0L && it.type == 0 } to false
            }
            if (episodeNumber < 0 || (episodeNumber == 0 && !allowZero)) return null to false
            return when (
                val mapping = mapBangumiEpisode(
                    localEpisodeNumber = episodeNumber.toLong(),
                    remoteEpisodes = episodes,
                    allowCumulativeSortFallback = allowCumulativeSortFallback,
                    siblingMinEpisode = siblingMinEpisode,
                    allowZero = allowZero,
                )
            ) {
                is BangumiEpisodeMapping.Mapped -> mapping.episode to false
                is BangumiEpisodeMapping.Conflict -> null to true
                else -> null to false
            }
        }

        internal data class SelectionResult(
            val chosen: BangumiCandidate?,
            val conflict: Boolean,
            val topScore: Int = 0,
            val margin: Int = 0,
            val rankedTopTwo: List<BangumiCandidate> = emptyList(),
        )

        internal fun disambiguateCandidates(
            candidates: List<BangumiCandidate>,
            queryTitle: String,
            targetSeason: Int?,
            episodeNumber: Int?,
            signals: MediaIdentitySignals? = null,
            allowedTypes: List<Int> = listOf(BANGUMI_ANIME_TYPE),
        ): SelectionResult {
            val valid = candidates.filter { it.subjectId > 0L && (it.type == null || it.type in allowedTypes) }
            if (valid.isEmpty()) return SelectionResult(null, conflict = false)

            // 低置信度拦截：
            // 1) 若全部查询词均为相机/录屏/杂片噪音名（IMG_/VID_/DSC_/ScreenRecording/纯数字/demo/test），标 conflict=true 静音不自动绑定，保留候选；
            // 2) 如果所有候选与查询词及 seriesRoot 均零重合，诚实拒绑；
            // 3) 保留英文/罗马音番剧（如 Violet Evergarden / Frieren）走服务端别名检索，但单候选零字面重合且无结构佐证低分时标 conflict=true。
            val referenceTitles = listOfNotNull(queryTitle.takeIf { it.isNotBlank() }, signals?.seriesRoot?.takeIf { it.isNotBlank() }).distinct()
            if (referenceTitles.isNotEmpty() && referenceTitles.all(::isNoiseVideoQuery)) {
                return SelectionResult(
                    chosen = valid.first(),
                    conflict = true,
                    topScore = 0,
                    margin = 0,
                    rankedTopTwo = valid.take(2),
                )
            }
            val plausible = if (referenceTitles.isNotEmpty()) {
                val matched = valid.filter { cand -> isTitlePlausibleForReferences(cand, referenceTitles) }
                if (matched.isEmpty()) return SelectionResult(null, conflict = false)
                if (signals != null || targetSeason != null) matched else valid
            } else {
                valid
            }

            if (plausible.size == 1) {
                val only = plausible.single()
                val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
                val hasDirectOverlap = referenceTitles.any { ref ->
                    hasTitleOverlap(ref, only.title) || (!only.originalTitle.isNullOrBlank() && hasTitleOverlap(ref, only.originalTitle))
                }
                val hasCorroboration = only.platform != null ||
                    only.episodeCount != null ||
                    only.ratingTotal != null ||
                    !only.date.isNullOrBlank() ||
                    signals?.seasonHint != null ||
                    signals?.episodeHint != null ||
                    signals?.yearHint != null
                val lowConfidenceSingle = referenceTitles.isNotEmpty() && !hasDirectOverlap && !hasCorroboration && s < 10
                return SelectionResult(
                    chosen = only,
                    conflict = lowConfidenceSingle,
                    topScore = s,
                    margin = s,
                    rankedTopTwo = listOf(only),
                )
            }

            val normQuery = normalizeTitle(queryTitle)
            // 1. 季号筛选（targetSeason==1 时保留无季标条目与显式第1季条目，绝不让字面「第一季」抹杀无后缀原版第一季！）
            val seasonFiltered = if (targetSeason != null) {
                if (targetSeason == 1) {
                    val s1Pool = plausible.filter {
                        val s = extractCandidateSeason(it)
                        s == null || s == 1
                    }
                    if (s1Pool.size == 1) {
                        val only = s1Pool.single()
                        val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
                        return SelectionResult(only, conflict = false, topScore = s, margin = s, rankedTopTwo = listOf(only))
                    }
                    s1Pool.ifEmpty { plausible }
                } else {
                    val exactSeason = plausible.filter { extractCandidateSeason(it) == targetSeason }
                    when {
                        exactSeason.size == 1 -> {
                            val only = exactSeason.single()
                            val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
                            return SelectionResult(only, conflict = false, topScore = s, margin = s, rankedTopTwo = listOf(only))
                        }
                        exactSeason.isNotEmpty() -> exactSeason
                        else -> plausible
                    }
                }
            } else {
                plausible
            }

            // 2. 精确标题匹配（含繁简折叠）
            val exactTitleMatches = seasonFiltered.filter { c ->
                normalizeTitle(c.title) == normQuery ||
                    c.originalTitle?.let(::normalizeTitle) == normQuery
            }
            if (exactTitleMatches.size == 1) {
                val only = exactTitleMatches.single()
                val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
                return SelectionResult(only, conflict = false, topScore = s, margin = s, rankedTopTwo = listOf(only))
            }

            val pool = exactTitleMatches.ifEmpty { seasonFiltered }
            // 3. 集数容量兜底排除明显过短剧集条目（如仅 1 话 PV/SP）
            val episodeFiltered = if (episodeNumber != null && episodeNumber > 1 && signals?.mediaFormHint != MediaFormHint.MOVIE) {
                pool.filter { c -> c.episodeCount == null || c.episodeCount == 0 || c.episodeCount >= episodeNumber }
                    .ifEmpty { pool }
            } else {
                pool
            }
            if (episodeFiltered.size == 1) {
                val only = episodeFiltered.single()
                val s = scoreCandidate(only, queryTitle, targetSeason, episodeNumber, signals)
                return SelectionResult(only, conflict = false, topScore = s, margin = s, rankedTopTwo = listOf(only))
            }

            // 4. 6 维加权复合评分
            val scored = episodeFiltered.map { c ->
                c to scoreCandidate(c, queryTitle, targetSeason, episodeNumber, signals)
            }.sortedByDescending { it.second }
            val top = scored[0]
            val second = scored[1]
            val margin = top.second - second.second
            val hasRichMetadata = signals != null ||
                top.first.platform != null || top.first.ratingTotal != null ||
                second.first.platform != null || second.first.ratingTotal != null
            val isDecisive = hasRichMetadata && margin >= DECISIVE_SCORE_MARGIN
            return SelectionResult(
                chosen = top.first,
                conflict = !isDecisive,
                topScore = top.second,
                margin = margin,
                rankedTopTwo = listOf(top.first, second.first),
            )
        }

        private fun scoreCandidate(
            candidate: BangumiCandidate,
            queryTitle: String,
            targetSeason: Int?,
            episodeNumber: Int?,
            signals: MediaIdentitySignals?,
        ): Int {
            var score = 0
            val normQuery = normalizeTitle(queryTitle)
            val titleNorm = normalizeTitle(candidate.title)
            val origNorm = candidate.originalTitle?.let(::normalizeTitle).orEmpty()

            // 维度 1：繁简折叠标题重合度
            score += when {
                normQuery.isNotEmpty() && (titleNorm == normQuery || origNorm == normQuery) -> 100
                normQuery.isNotEmpty() && (titleNorm.contains(normQuery) || origNorm.contains(normQuery)) -> 50
                normQuery.isNotEmpty() && (normQuery.contains(titleNorm) && titleNorm.length >= 2) -> 35
                else -> (charOverlapRatio(normQuery, titleNorm) * 35.0).roundToInt()
            }

            // 维度 2：篇章副标题 + 季标 + 最终季
            val arc = signals?.arcSubtitle?.let(::normalizeTitle)?.takeIf { it.isNotEmpty() }
            if (arc != null) {
                if (titleNorm.contains(arc) || origNorm.contains(arc)) score += 65
            }
            if (signals?.isFinalSeason == true) {
                val folded = MediaIdentityParser.foldCjkVariants(candidate.title + " " + candidate.originalTitle.orEmpty()).lowercase()
                if (folded.contains("最终季") || folded.contains("完结篇") || folded.contains("final")) {
                    score += 75
                }
            }
            if (targetSeason != null) {
                val explicit = extractCandidateSeason(candidate)
                if (explicit == targetSeason) score += 80
                else if (targetSeason == 1 && explicit == null) score += 30
                else if (explicit != null && explicit != targetSeason) score -= 45
            }
            val targetPart = signals?.partHint
            if (targetPart != null) {
                val candPart = extractCandidatePart(candidate)
                when {
                    candPart == targetPart -> score += 65
                    targetPart == 1 && candPart == null -> score += 20
                    candPart != null && candPart != targetPart -> score -= 40
                }
            }

            // 维度 3：platform 作品形态与同目录容量一致性（仅当 candidate.platform 非空或 signals 明确指定形态时生效）
            val platform = candidate.platform?.trim().orEmpty()
            val wantMovie = signals?.mediaFormHint == MediaFormHint.MOVIE
            val wantOva = signals?.mediaFormHint == MediaFormHint.OVA
            val wantTv = signals?.mediaFormHint == MediaFormHint.TV ||
                (signals != null && signals.regularSiblingCount >= 3 && !wantMovie && !wantOva) ||
                ((episodeNumber ?: 0) >= 2 && !wantMovie && !wantOva) ||
                (signals != null && signals.categoryHint == io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint.REAL &&
                    !wantMovie && !wantOva && (signals.seasonHint != null || episodeNumber != null))
            if (platform.isNotEmpty()) {
                when {
                    wantMovie && platform in MOVIE_PLATFORMS -> score += 50
                    wantMovie && platform in TV_SERIES_PLATFORMS -> score -= 25
                    wantOva && platform == "OVA" -> score += 45
                    wantTv && platform in TV_SERIES_PLATFORMS -> score += 25
                    wantTv && platform in MOVIE_PLATFORMS -> score -= 45
                }
            } else if (wantMovie) {
                val foldedTitle = MediaIdentityParser.foldCjkVariants(candidate.title)
                if (foldedTitle.contains("剧场版") || foldedTitle.contains("Movie", ignoreCase = true)) {
                    score += 35
                }
            }

            // 维度 4：集数容量
            val epCount = candidate.episodeCount ?: 0
            if (epCount > 1) {
                score += 10
                if (episodeNumber != null && episodeNumber > 1 && epCount >= episodeNumber) {
                    score += 10
                }
            } else if (wantMovie && epCount == 1) {
                score += 10
            }

            // 维度 5：年份邻近度
            val targetYear = signals?.yearHint
            val candYear = candidate.date?.take(4)?.toIntOrNull()
            if (targetYear != null && candYear != null) {
                val diff = abs(targetYear - candYear)
                score += when {
                    diff == 0 -> 25
                    diff == 1 -> 12
                    diff > 3 -> -15
                    else -> 0
                }
            }

            // 维度 6：ratingTotal 温和热度平局打破（最多 +12，无 ratingTotal 时 +0 保持原有冲突判定）
            val ratingTotal = candidate.ratingTotal
            if (ratingTotal != null && ratingTotal > 0) {
                score += (log10(ratingTotal.toDouble() + 1.0) * 3.0).roundToInt().coerceIn(0, 12)
            }
            return score
        }

        private fun extractCandidateSeason(c: BangumiCandidate): Int? =
            MediaIdentityParser.extractExplicitSeason(c.title)
                ?: c.originalTitle?.let(MediaIdentityParser::extractExplicitSeason)

        private val CANDIDATE_PART_REGEX = Regex(
            """(?i)(?:\b(?:part|cour)\s*[.\-_]?\s*(0?[1-9]|II|III|IV)\b|第\s*([1-4一二三四])\s*(?:部分|クール))""",
        )
        private val CANDIDATE_PART2_TEXT_REGEX = Regex("""(下半|後編|后编|後篇|后篇|第2クール|2nd\s+cour|(?:^|[\s._\-(\[【])(?:后|後)半(?:$|[\s._\-)\]】季篇]))""", RegexOption.IGNORE_CASE)
        private val CANDIDATE_PART1_TEXT_REGEX = Regex("""(上半|前編|前编|前篇|第1クール|1st\s+cour|(?:^|[\s._\-(\[【])前半(?:$|[\s._\-)\]】季篇]))""", RegexOption.IGNORE_CASE)

        internal fun extractCandidatePart(c: BangumiCandidate): Int? {
            fun parseRaw(raw: String?): Int? {
                val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val m = CANDIDATE_PART_REGEX.find(s)
                if (m != null) {
                    val tok = m.groupValues[1].ifEmpty { m.groupValues[2] }.uppercase()
                    return when (tok) {
                        "I", "1", "01", "一" -> 1
                        "II", "2", "02", "二" -> 2
                        "III", "3", "03", "三" -> 3
                        "IV", "4", "04", "四" -> 4
                        else -> tok.toIntOrNull()?.takeIf { it in 1..9 }
                    }
                }
                if (CANDIDATE_PART2_TEXT_REGEX.containsMatchIn(s)) return 2
                if (CANDIDATE_PART1_TEXT_REGEX.containsMatchIn(s)) return 1
                return null
            }
            return parseRaw(c.title) ?: parseRaw(c.originalTitle)
        }

        internal fun computeAutoCacheTtlMillis(
            airDate: String?,
            conflict: Boolean,
            nowMs: Long = currentTimeMillis(),
        ): Long {
            if (conflict) return BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS
            val airedMs = parseIsoDateApproxMillis(airDate) ?: return BangumiAttributionCacheRepository.DEFAULT_AUTO_TTL_MS
            val ageMs = nowMs - airedMs
            // 开播不足 180 天的新番使用 24h 短 TTL（及时同步分集/续作更新）
            return if (ageMs < NEW_ANIME_WINDOW_MS) {
                BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS
            } else {
                BangumiAttributionCacheRepository.DEFAULT_AUTO_TTL_MS
            }
        }

        private fun parseIsoDateApproxMillis(raw: String?): Long? {
            val s = raw?.trim()?.takeIf { it.length >= 10 } ?: return null
            val year = s.substring(0, 4).toIntOrNull() ?: return null
            val month = s.substring(5, 7).toIntOrNull()?.takeIf { it in 1..12 } ?: return null
            val day = s.substring(8, 10).toIntOrNull()?.takeIf { it in 1..31 } ?: return null
            return runCatching {
                java.time.LocalDate.of(year, month, day)
                    .atStartOfDay(java.time.ZoneOffset.UTC)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }

        private const val NEW_ANIME_WINDOW_MS = 180L * 24L * 60L * 60L * 1_000L

        private val NOISE_VIDEO_QUERY_REGEX = Regex(
            "(?i)^(?:img|vid|dsc|pxl|mov|mvi|rec|mvimg|wx_camera|screen[_\\s-]?record(?:ing)?|camera|video|movie|clip|demo|test|sample)[_\\s\\-0-9]*$|^\\d{4,}$",
        )

        internal fun isNoiseVideoQuery(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return true
            if (NOISE_VIDEO_QUERY_REGEX.matches(trimmed)) return true
            val norm = normalizeTitle(trimmed)
            return norm.isEmpty() || norm.all { it.isDigit() }
        }

        private fun isTitlePlausibleForReferences(candidate: BangumiCandidate, references: List<String>): Boolean {
            for (ref in references) {
                if (isNoiseVideoQuery(ref)) continue
                if (hasTitleOverlap(ref, candidate.title)) return true
                if (!candidate.originalTitle.isNullOrBlank() && hasTitleOverlap(ref, candidate.originalTitle)) return true
                // 纯 ASCII 合法番名/缩写（如 EVA、Violet Evergarden、Suzume、Frieren）交由 Bangumi 服务端别名检索，不误拒中文/日文主标题
                val normRef = normalizeTitle(ref)
                if (normRef.isNotEmpty() && normRef.all { it in 'a'..'z' || it in '0'..'9' }) return true
            }
            // 若条目没有中文译名而只有日文假名标题，不误拒 Bangumi 服务端已搜出的结果
            val hasKanaOnly = candidate.title.any { it in '\u3040'..'\u30FF' } &&
                (candidate.originalTitle == null || candidate.title == candidate.originalTitle)
            return hasKanaOnly
        }

        private fun hasTitleOverlap(a: String, b: String): Boolean {
            val na = normalizeTitle(a)
            val nb = normalizeTitle(b)
            if (na.isEmpty() || nb.isEmpty()) return false
            if (na == nb || na.contains(nb) || nb.contains(na)) return true
            return charOverlapRatio(na, nb) >= 0.34
        }

        private fun charOverlapRatio(a: String, b: String): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val setA = a.toSet()
            val setB = b.toSet()
            val common = setA.count { it in setB }
            return common.toDouble() / minOf(setA.size, setB.size).toDouble()
        }

        private fun normalizeTitle(raw: String): String =
            MediaIdentityParser.normalizeForMatch(raw)

        private const val DECISIVE_SCORE_MARGIN = 35
        private val MOVIE_PLATFORMS = setOf("剧场版", "电影")
        private val TV_SERIES_PLATFORMS = setOf("TV", "WEB", "日剧", "美剧", "华语剧", "欧美剧", "韩剧", "英剧", "港剧", "台剧", "电视剧", "网剧")
    }
}
