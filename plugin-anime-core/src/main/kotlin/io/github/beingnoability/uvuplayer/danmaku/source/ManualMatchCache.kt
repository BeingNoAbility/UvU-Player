package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.plugin.internal.PluginKeyValueStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

@Serializable
data class ManualMatchCacheEntry(
    val episodeId: Long,
    val animeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    val updatedAt: Long,
    val matchMethod: String? = null,
    val episodeOrdinal: Int? = null,
)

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

class ManualMatchCacheRepository(private val storage: PluginKeyValueStorage) {
    private val key = "manual_match_cache"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), ManualMatchCacheEntry.serializer())
    private val mutex = Mutex()

    suspend fun load(fileHash: String): ManualMatchCacheEntry? = loadAll()[fileHash]

    suspend fun save(fileHash: String, entry: ManualMatchCacheEntry) {
        mutex.withLock {
            val map = loadAll().toMutableMap()
            map[fileHash] = entry
            val trimmed = if (map.size > MAX) {
                map.entries.sortedByDescending { it.value.updatedAt }.take(MAX).associate { it.key to it.value }
            } else {
                map
            }
            storage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun clear(fileHash: String) {
        mutex.withLock {
            val map = loadAll().toMutableMap()
            if (map.remove(fileHash) != null) {
                storage.putString(key, json.encodeToString(serializer, map))
            }
        }
    }

    private suspend fun loadAll(): Map<String, ManualMatchCacheEntry> {
        val raw = storage.getString(key) ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    private companion object {
        const val MAX = 200
    }
}
