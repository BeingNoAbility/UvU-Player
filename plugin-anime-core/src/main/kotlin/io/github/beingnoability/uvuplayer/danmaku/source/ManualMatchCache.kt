package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.domain.MediaFormHint
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.plugin.internal.PluginKeyValueStorage
import io.github.beingnoability.uvuplayer.plugin.internal.pluginTimeMillis
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

const val DEFAULT_DANMAKU_PROVIDER_ID: String = "dandanplay"

@Serializable
data class ManualMatchCacheEntry(
    val episodeId: String,
    val seriesId: String,
    val seriesTitle: String,
    val episodeTitle: String,
    val updatedAt: Long,
    val providerId: String = DEFAULT_DANMAKU_PROVIDER_ID,
    val matchMethod: String? = null,
    val episodeOrdinal: Int? = null,
    val expiresAt: Long? = null,
    val explicitlyEmpty: Boolean = false,
) {
    val isManual: Boolean
        get() = explicitlyEmpty || matchMethod == DanmakuMatchMethod.MANUAL.name
}

/**
 * 同目录弹幕绑定：用于将手动匹配（或高置信自动匹配）的番剧与集号偏移传播到同目录后续剧集。
 * 严格遵循反投毒门控（拒绝异构目录、泛用目录、剧场版及特殊集）。
 */
@Serializable
data class FolderDanmakuBinding(
    val seriesId: String,
    val seriesTitle: String,
    val providerId: String = DEFAULT_DANMAKU_PROVIDER_ID,
    val episodeOffset: Int = 0,
    val mediaForm: String = MediaFormHint.UNKNOWN.name,
    val sampleFileTitle: String = "",
    val updatedAtMs: Long,
    val manual: Boolean = false,
    val expiresAt: Long? = null,
)

fun canWriteFolderDanmakuBinding(
    folderCacheKey: String?,
    signals: MediaIdentitySignals?,
    pickedNumericEpisode: Int?,
    localNumericEpisode: Int?,
): Boolean {
    if (folderCacheKey.isNullOrBlank() || signals == null) return false
    if (signals.isHeterogeneousFolder || signals.isGenericFolder) return false
    if (signals.isSpecial) return false
    if (signals.mediaFormHint == MediaFormHint.MOVIE ||
        signals.mediaFormHint == MediaFormHint.OVA ||
        signals.mediaFormHint == MediaFormHint.SP
    ) {
        return false
    }
    return pickedNumericEpisode != null && pickedNumericEpisode > 0 &&
        localNumericEpisode != null && localNumericEpisode > 0
}

fun shouldUseFolderDanmakuBinding(
    binding: FolderDanmakuBinding,
    signals: MediaIdentitySignals?,
): Boolean {
    if (signals == null || signals.isGenericFolder || signals.isHeterogeneousFolder) return false
    if (signals.isSpecial) return false
    val cachedForm = runCatching { MediaFormHint.valueOf(binding.mediaForm) }.getOrDefault(MediaFormHint.UNKNOWN)
    val curForm = signals.mediaFormHint
    if (curForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP)) return false
    if (cachedForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {
        return false
    }
    val fileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot
    if (fileTitle.isNotBlank()) {
        val overlapCached = hasDanmakuTitleOverlap(fileTitle, binding.seriesTitle)
        val overlapRoot = hasDanmakuTitleOverlap(fileTitle, signals.seriesRoot)
        val overlapSample = binding.sampleFileTitle.isNotBlank() && hasDanmakuTitleOverlap(fileTitle, binding.sampleFileTitle)
        if (!overlapCached && !overlapRoot && !overlapSample) {
            val fileIsPureLatin = isPureLatinDanmakuTitle(fileTitle)
            val sameScriptConflict = if (fileIsPureLatin) {
                (binding.sampleFileTitle.isNotBlank() && isPureLatinDanmakuTitle(binding.sampleFileTitle)) ||
                    (binding.seriesTitle.isNotBlank() && isPureLatinDanmakuTitle(binding.seriesTitle)) ||
                    (signals.seriesRoot.isNotBlank() && isPureLatinDanmakuTitle(signals.seriesRoot))
            } else {
                true
            }
            if (sameScriptConflict) return false
        }
    }
    return true
}

private fun isPureLatinDanmakuTitle(raw: String): Boolean {
    val norm = MediaIdentityParser.normalizeForMatch(raw)
    return norm.isNotEmpty() && norm.all { it in 'a'..'z' || it in '0'..'9' }
}

private fun hasDanmakuTitleOverlap(a: String, b: String): Boolean {
    val na = MediaIdentityParser.normalizeForMatch(a)
    val nb = MediaIdentityParser.normalizeForMatch(b)
    if (na.isEmpty() || nb.isEmpty()) return false
    if (na == nb || na.contains(nb) || nb.contains(na)) return true
    val setA = na.toSet()
    val setB = nb.toSet()
    val common = setA.count { it in setB }
    return common.toDouble() / minOf(setA.size, setB.size).toDouble() >= 0.34
}

fun isDanmakuShortcutCompatible(
    savedAnimeId: Long?,
    savedMatchMethod: String?,
    expectedAnimeId: Long?,
    identityConstrained: Boolean,
    savedEpisodeOrdinal: Int? = null,
    expectedEpisodeOrdinal: Int? = null,
): Boolean {
    if (savedMatchMethod == DanmakuMatchMethod.MANUAL.name) return true
    if (!identityConstrained) return true
    if (expectedAnimeId == null || savedAnimeId != expectedAnimeId) return false
    return expectedEpisodeOrdinal == null || savedEpisodeOrdinal == expectedEpisodeOrdinal
}

class ManualMatchCacheRepository(
    private val storage: PluginKeyValueStorage,
    private val nowMillis: () -> Long = ::pluginTimeMillis,
) {
    private val key = "manual_match_cache"
    private val folderKey = "folder_danmaku_binding_cache"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), ManualMatchCacheEntry.serializer())
    private val folderSerializer = MapSerializer(String.serializer(), FolderDanmakuBinding.serializer())
    private val mutex = Mutex()

    suspend fun load(fileHash: String): ManualMatchCacheEntry? {
        if (fileHash.isBlank()) return null
        val entry = loadAll()[fileHash] ?: return null
        if (isEntryExpired(entry.isManual, entry.expiresAt, nowMillis())) {
            clear(fileHash)
            return null
        }
        return entry
    }

    suspend fun save(
        fileHash: String,
        entry: ManualMatchCacheEntry,
        ttlMillis: Long? = null,
    ) {
        if (fileHash.isBlank()) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            val existing = map[fileHash]
            if (existing != null && existing.isManual && !entry.isManual) return
            val effectiveExpiresAt = if (entry.isManual) {
                null
            } else {
                entry.expiresAt ?: (nowMillis() + (ttlMillis ?: DEFAULT_AUTO_TTL_MS))
            }
            map[fileHash] = entry.copy(expiresAt = effectiveExpiresAt)
            val trimmed = if (map.size > MAX) {
                map.entries.sortedByDescending { it.value.updatedAt }.take(MAX).associate { it.key to it.value }
            } else {
                map
            }
            storage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun saveExplicitEmpty(
        fileHash: String,
        providerId: String = DEFAULT_DANMAKU_PROVIDER_ID,
    ) {
        if (fileHash.isBlank()) return
        save(
            fileHash = fileHash,
            entry = ManualMatchCacheEntry(
                episodeId = "",
                seriesId = "",
                seriesTitle = "",
                episodeTitle = "",
                updatedAt = nowMillis(),
                providerId = providerId,
                matchMethod = DanmakuMatchMethod.MANUAL.name,
                expiresAt = null,
                explicitlyEmpty = true,
            ),
        )
    }

    suspend fun clear(fileHash: String) {
        if (fileHash.isBlank()) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            if (map.remove(fileHash) != null) {
                storage.putString(key, json.encodeToString(serializer, map))
            }
        }
    }

    suspend fun loadFolder(folderCacheKey: String): FolderDanmakuBinding? {
        if (folderCacheKey.isBlank()) return null
        val entry = loadAllFolders()[folderCacheKey] ?: return null
        if (isEntryExpired(entry.manual, entry.expiresAt, nowMillis())) {
            clearFolderIfAuto(folderCacheKey)
            return null
        }
        return entry
    }

    suspend fun saveFolder(
        folderCacheKey: String,
        binding: FolderDanmakuBinding,
        ttlMillis: Long? = null,
    ) {
        if (folderCacheKey.isBlank() || binding.seriesId.isBlank()) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[folderCacheKey]
            if (existing != null && existing.manual && !binding.manual) return
            val now = nowMillis()
            val effectiveExpiresAt = if (binding.manual) {
                null
            } else {
                binding.expiresAt ?: (now + (ttlMillis ?: DEFAULT_AUTO_TTL_MS))
            }
            map[folderCacheKey] = binding.copy(
                updatedAtMs = if (binding.updatedAtMs > 0L) binding.updatedAtMs else now,
                expiresAt = effectiveExpiresAt,
            )
            val trimmed = if (map.size > MAX_FOLDERS) {
                map.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_FOLDERS).associate { it.key to it.value }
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

    /** 仅删除非手动目录绑定（单集删历史时严禁误杀用户手动目录绑定）。 */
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

    private suspend fun loadAll(): Map<String, ManualMatchCacheEntry> {
        val raw = storage.getString(key) ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    private suspend fun loadAllFolders(): Map<String, FolderDanmakuBinding> {
        val raw = storage.getString(folderKey) ?: return emptyMap()
        return runCatching { json.decodeFromString(folderSerializer, raw) }.getOrDefault(emptyMap())
    }

    companion object {
        private const val MAX = 200
        private const val MAX_FOLDERS = 200
        const val DEFAULT_AUTO_TTL_MS = 14L * 24L * 60L * 60L * 1_000L
        const val SHORT_AUTO_TTL_MS = 24L * 60L * 60L * 1_000L

        internal fun isEntryExpired(
            isManual: Boolean,
            expiresAtMs: Long?,
            nowMs: Long,
        ): Boolean = !isManual && expiresAtMs != null && nowMs > expiresAtMs
    }
}
