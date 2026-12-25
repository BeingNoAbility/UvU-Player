package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

enum class BangumiAttributionSource {
    MANUAL_OVERRIDE,
    MANUAL_EMPTY,
    EXTERNAL_METADATA,
    LOCAL_CACHE,
    DANDAN_BRIDGE,
    BANGUMI_SEARCH,
}

data class StandaloneAttributionRequest(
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

data class FolderConsensusSaveRequest(
    val folderCacheKey: String,
    val subjectId: Long,
    val animeTitle: String = "",
    val mediaForm: MediaFormHint = MediaFormHint.UNKNOWN,
    val dandanAnimeId: Long = 0L,
    val sampleFileTitle: String = "",
    val manual: Boolean = false,
    val subjectType: Int? = null,
    val ttlMillis: Long? = null,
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
    private val folderKey = "bangumi_folder_consensus_cache"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val folderSerializer = MapSerializer(String.serializer(), FolderConsensusCacheEntry.serializer())
    private val mutex = Mutex()

    suspend fun loadFolder(folderCacheKey: String): FolderConsensusCacheEntry? {
        if (folderCacheKey.isBlank()) return null
        val entry = loadAllFolders()[folderCacheKey] ?: return null
        if (isCacheExpired(entry.manual, entry.updatedAt, entry.expiresAt, nowMillis())) {
            clearFolderIfAuto(folderCacheKey)
            return null
        }
        return entry
    }

    suspend fun saveFolder(request: FolderConsensusSaveRequest) {
        if (request.folderCacheKey.isBlank() || request.subjectId <= 0L) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[request.folderCacheKey]
            if (existing != null && existing.manual && !request.manual) return
            val now = nowMillis()
            val effectiveExpiresAt = if (request.manual) null else now + (request.ttlMillis ?: DEFAULT_AUTO_TTL_MS)
            map[request.folderCacheKey] = FolderConsensusCacheEntry(
                subjectId = request.subjectId,
                animeTitle = request.animeTitle,
                mediaForm = request.mediaForm.name,
                dandanAnimeId = request.dandanAnimeId,
                sampleFileTitle = request.sampleFileTitle,
                subjectType = request.subjectType?.takeIf { it > 0 },
                manual = request.manual,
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
            storage.remove(folderKey)
        }
    }

    private suspend fun loadAllFolders(): Map<String, FolderConsensusCacheEntry> {
        val raw = storage.getString(folderKey) ?: return emptyMap()
        return runCatching { json.decodeFromString(folderSerializer, raw) }.getOrDefault(emptyMap())
    }

    companion object {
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
