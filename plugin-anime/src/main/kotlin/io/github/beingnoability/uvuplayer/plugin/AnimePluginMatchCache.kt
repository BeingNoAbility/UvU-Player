package io.github.beingnoability.uvuplayer.plugin

import io.github.beingnoability.uvuplayer.plugin.internal.PluginKeyValueBatch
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
 * 避免依赖播放器私有数据库表。支持 `edit {}` 批量合并单次落盘，减少每集 I/O 次数。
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
            if (map[key] == value) return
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

    override suspend fun edit(block: PluginKeyValueBatch.() -> Unit) {
        mutex.withLock {
            val map = ensureLoadedLocked()
            var dirty = false
            val batch = object : PluginKeyValueBatch {
                override fun putString(key: String, value: String) {
                    if (map[key] != value) {
                        map[key] = value
                        dirty = true
                    }
                }

                override fun remove(key: String) {
                    if (map.remove(key) != null) {
                        dirty = true
                    }
                }
            }
            block(batch)
            if (dirty) {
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

    /** 导出全部插件绑定缓存快照 JSON（供 SPI v1 统一备份归档调用）。 */
    suspend fun exportSnapshotJson(): String = mutex.withLock {
        val map = ensureLoadedLocked()
        json.encodeToString(mapSerializer, map)
    }

    /** 合并导入插件绑定缓存快照 JSON。 */
    suspend fun importSnapshotJson(raw: String) {
        if (raw.isBlank()) return
        val incoming = runCatching { json.decodeFromString(mapSerializer, raw) }.getOrNull() ?: return
        if (incoming.isEmpty()) return
        mutex.withLock {
            val map = ensureLoadedLocked()
            map.putAll(incoming)
            persistLocked(map)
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
    val folderCacheKeys: Set<String> = emptySet(),
)

internal data class MediaCacheRemovalPlan(
    val matchCacheKeys: Set<String>,
    val attributionCacheKeys: Set<String>,
    val unsharedFolderCacheKeys: Set<String>,
)

/**
 * 关联播放器的 `mediaKey` 与插件内弹幕/Bangumi/目录缓存键，确保用户从历史页删除/清空时同步清理插件缓存，
 * 且删除单集时仅在无其他残余 `mediaKey` 共享该目录时返回待清理的 `folderCacheKey`。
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
        folderCacheKey: String? = null,
    ) {
        if (mediaKey.isBlank()) return
        if (matchCacheKey.isNullOrBlank() && attributionCacheKey.isNullOrBlank() && folderCacheKey.isNullOrBlank()) return
        mutex.withLock {
            val map = loadLocked().toMutableMap()
            val prev = map[mediaKey] ?: MediaCacheIndexEntry()
            val next = MediaCacheIndexEntry(
                matchCacheKeys = if (matchCacheKey.isNullOrBlank()) prev.matchCacheKeys else prev.matchCacheKeys + matchCacheKey,
                attributionCacheKeys = if (attributionCacheKey.isNullOrBlank()) prev.attributionCacheKeys else prev.attributionCacheKeys + attributionCacheKey,
                folderCacheKeys = if (folderCacheKey.isNullOrBlank()) prev.folderCacheKeys else prev.folderCacheKeys + folderCacheKey,
            )
            if (next == prev && mediaKey in map) return
            map[mediaKey] = next
            val trimmed = if (map.size > MAX_INDEXED_MEDIA) {
                map.entries.drop(map.size - MAX_INDEXED_MEDIA).associate { it.key to it.value }
            } else map
            kvStorage.putString(key, json.encodeToString(serializer, trimmed))
        }
    }

    suspend fun consumeForRemoval(mediaKey: String): Pair<Set<String>, Set<String>> {
        val plan = consumeForRemovalPlan(mediaKey)
        return plan.matchCacheKeys to plan.attributionCacheKeys
    }

    suspend fun consumeForRemovalPlan(mediaKey: String): MediaCacheRemovalPlan {
        if (mediaKey.isBlank()) return MediaCacheRemovalPlan(emptySet(), emptySet(), emptySet())
        return mutex.withLock {
            val map = loadLocked().toMutableMap()
            val removed = map.remove(mediaKey)
            if (removed != null) {
                kvStorage.putString(key, json.encodeToString(serializer, map))
                val stillReferencedFolders = map.values.flatMapTo(HashSet()) { it.folderCacheKeys }
                val unsharedFolders = removed.folderCacheKeys.filterTo(LinkedHashSet()) { it !in stillReferencedFolders }
                MediaCacheRemovalPlan(
                    matchCacheKeys = removed.matchCacheKeys + mediaKey,
                    attributionCacheKeys = removed.attributionCacheKeys + mediaKey,
                    unsharedFolderCacheKeys = unsharedFolders,
                )
            } else {
                MediaCacheRemovalPlan(
                    matchCacheKeys = setOf(mediaKey),
                    attributionCacheKeys = setOf(mediaKey),
                    unsharedFolderCacheKeys = emptySet(),
                )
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
