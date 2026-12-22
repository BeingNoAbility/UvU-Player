package io.github.beingnoability.uvuplayer.plugin

import io.github.beingnoability.uvuplayer.plugin.internal.PluginKeyValueStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 持久化到插件私有目录 JSON 文件的轻量 KV 存储，供 `:plugin-anime-core` 的
 * `ManualMatchCacheRepository` 与 `BangumiAttributionCacheRepository` 共用，
 * 避免依赖播放器私有数据库表。
 */
internal class FilePluginKeyValueStorage(
    private val file: File,
) : PluginKeyValueStorage {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())
    private var loadedCache: MutableMap<String, String>? = null

    override suspend fun getString(key: String, default: String?): String? = mutex.withLock {
        val map = ensureLoadedLocked()
        map[key] ?: default
    }

    override suspend fun putString(key: String, value: String) {
        mutex.withLock {
            val map = ensureLoadedLocked()
            map[key] = value
            persistLocked(map)
        }
    }

    override suspend fun remove(key: String) {
        mutex.withLock {
            val map = ensureLoadedLocked()
            if (map.remove(key) != null) {
                persistLocked(map)
            }
        }
    }

    suspend fun clearAll() {
        mutex.withLock {
            loadedCache = linkedMapOf()
            withContext(Dispatchers.IO) {
                runCatching { file.delete() }
            }
        }
    }

    /** 在互斥锁内读取磁盘缓存文件字节数，避免与 `.tmp` 原子写入产生竞态。 */
    suspend fun sizeBytes(): Long = mutex.withLock {
        withContext(Dispatchers.IO) {
            file.takeIf { it.isFile }?.length() ?: 0L
        }
    }

    private suspend fun ensureLoadedLocked(): MutableMap<String, String> {
        loadedCache?.let { return it }
        val map = withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext linkedMapOf()
            runCatching {
                val text = file.readText(Charsets.UTF_8)
                json.decodeFromString(mapSerializer, text).toMutableMap()
            }.getOrElse { linkedMapOf() }
        }
        loadedCache = map
        return map
    }

    private suspend fun persistLocked(map: Map<String, String>) {
        withContext(Dispatchers.IO) {
            file.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            val tmp = File(file.parentFile, ".${file.name}.tmp")
            tmp.writeText(json.encodeToString(mapSerializer, map), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

@Serializable
private data class MediaCacheIndexEntry(
    val matchCacheKeys: Set<String> = emptySet(),
    val attributionCacheKeys: Set<String> = emptySet(),
)

/**
 * 关联播放器的 `mediaKey` 与插件内弹幕/Bangumi 缓存键，确保用户从历史页删除/清空时同步清理插件缓存。
 */
internal class AnimePluginMediaKeyIndex(
    private val kvStorage: PluginKeyValueStorage,
) {
    private val mutex = Mutex()
    private val key = "media_key_cache_index"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), MediaCacheIndexEntry.serializer())

    suspend fun link(
        mediaKey: String,
        matchCacheKey: String? = null,
        attributionCacheKey: String? = null,
    ) {
        if (mediaKey.isBlank()) return
        if (matchCacheKey.isNullOrBlank() && attributionCacheKey.isNullOrBlank()) return
        mutex.withLock {
            val map = loadLocked().toMutableMap()
            val prev = map[mediaKey] ?: MediaCacheIndexEntry()
            val next = MediaCacheIndexEntry(
                matchCacheKeys = if (matchCacheKey.isNullOrBlank()) prev.matchCacheKeys else prev.matchCacheKeys + matchCacheKey,
                attributionCacheKeys = if (attributionCacheKey.isNullOrBlank()) prev.attributionCacheKeys else prev.attributionCacheKeys + attributionCacheKey,
            )
            map[mediaKey] = next
            val trimmed = if (map.size > MAX_INDEXED_MEDIA) {
                map.entries.drop(map.size - MAX_INDEXED_MEDIA).associate { it.key to it.value }
            } else map
            kvStorage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun consumeForRemoval(mediaKey: String): Pair<Set<String>, Set<String>> {
        if (mediaKey.isBlank()) return emptySet<String>() to emptySet()
        return mutex.withLock {
            val map = loadLocked().toMutableMap()
            val removed = map.remove(mediaKey)
            if (removed != null) {
                kvStorage.putString(key, json.encodeToString(serializer, map))
                (removed.matchCacheKeys + mediaKey) to (removed.attributionCacheKeys + mediaKey)
            } else {
                setOf(mediaKey) to setOf(mediaKey)
            }
        }
    }

    private suspend fun loadLocked(): Map<String, MediaCacheIndexEntry> {
        val raw = kvStorage.getString(key) ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    private companion object {
        const val MAX_INDEXED_MEDIA = 400
    }
}
