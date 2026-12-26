package io.github.beingnoability.uvuplayer.ext.danmaku.android

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuFolderBinding
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import kotlin.math.abs
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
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

internal const val ALL_SOURCES_SENTINEL: String = "*"

/** 持久化到扩展专属目录 JSON 文件的原子 KV 存储，支持按条目合并备份恢复。 */
internal class FileSourceKeyValueStore(
    private val file: File,
) : SourceKeyValueStore {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())
    private var loadedCache: MutableMap<String, String>? = null

    override suspend fun getString(key: String, default: String?): String? = mutex.withLock {
        ensureLoadedLocked()[key] ?: default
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
            if (map.remove(key) != null) persistLocked(map)
        }
    }

    override suspend fun edit(block: SourceKeyValueBatch.() -> Unit) {
        mutex.withLock {
            val map = ensureLoadedLocked()
            var dirty = false
            val batch = object : SourceKeyValueBatch {
                override fun putString(key: String, value: String) {
                    if (map[key] != value) {
                        map[key] = value
                        dirty = true
                    }
                }
                override fun remove(key: String) {
                    if (map.remove(key) != null) dirty = true
                }
            }
            block(batch)
            if (dirty) persistLocked(map)
        }
    }

    suspend fun clearAll() {
        mutex.withLock {
            loadedCache = linkedMapOf()
            withContext(Dispatchers.IO) { runCatching { file.delete() } }
        }
    }

    suspend fun sizeBytes(): Long = mutex.withLock {
        withContext(Dispatchers.IO) { file.takeIf { it.isFile }?.length() ?: 0L }
    }

    private suspend fun ensureLoadedLocked(): MutableMap<String, String> {
        loadedCache?.let { return it }
        val map = withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext linkedMapOf()
            runCatching {
                json.decodeFromString(mapSerializer, file.readText(Charsets.UTF_8)).toMutableMap()
            }.getOrElse { linkedMapOf() }
        }
        loadedCache = map
        return map
    }

    private suspend fun persistLocked(map: Map<String, String>) {
        withContext(Dispatchers.IO) {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val tmp = File(file.parentFile, ".${file.name}.tmp")
            tmp.writeText(json.encodeToString(mapSerializer, map), Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

@Serializable
data class DanmakuEpisodeBinding(
    val sourceId: String,
    val itemId: String,
    val seriesId: String = "",
    val seriesTitle: String = "",
    val itemTitle: String = "",
    val originKind: String = MatchOriginKind.NONE.name,
    val updatedAtMs: Long,
    val expiresAtMs: Long? = null,
    val manual: Boolean = false,
    val explicitlyEmpty: Boolean = false,
    val userTimeOffsetSec: Double? = null,
) {
    val isManualOrEmpty: Boolean get() = manual || explicitlyEmpty
}

@Serializable
data class DanmakuBindingBackupPayload(
    val schemaVersion: Int = 1,
    val episodeBindings: Map<String, DanmakuEpisodeBinding> = emptyMap(),
    val folderBindings: Map<String, DanmakuFolderBinding> = emptyMap(),
)

/**
 * 通用多源弹幕绑定仓储：
 * - 单集键隔离维度 `(sourceId, mediaCacheKey)`，域级置空哨兵键为 `(*, mediaCacheKey)`（阻断全部回落源复活）；
 * - 目录键隔离维度 `(sourceId, folderCacheKey)`；
 * - 备份导入按复合键合并（绝不整串覆盖其他源的已有手动绑定）。
 */
class DanmakuBindingStore(
    private val kvStore: SourceKeyValueStore,
    private val nowMillis: () -> Long = ::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val epSerializer = MapSerializer(String.serializer(), DanmakuEpisodeBinding.serializer())
    private val folderSerializer = MapSerializer(String.serializer(), DanmakuFolderBinding.serializer())
    private val indexSerializer = MapSerializer(String.serializer(), MediaIndexEntry.serializer())
    private val mutex = Mutex()

    @Serializable
    private data class MediaIndexEntry(
        val mediaCacheKeys: Set<String> = emptySet(),
        val folderCacheKeys: Set<String> = emptySet(),
    )

    fun compositeKey(sourceId: String, key: String): String = "$sourceId|$key"

    suspend fun isDomainExplicitlyEmpty(mediaCacheKey: String): Boolean {
        if (mediaCacheKey.isBlank()) return false
        val entry = loadEpisode(ALL_SOURCES_SENTINEL, mediaCacheKey) ?: return false
        return entry.explicitlyEmpty
    }

    suspend fun saveDomainExplicitEmpty(mediaCacheKey: String, mediaKeyForIndex: String? = null) {
        if (mediaCacheKey.isBlank()) return
        saveEpisode(
            sourceId = ALL_SOURCES_SENTINEL,
            mediaCacheKey = mediaCacheKey,
            binding = DanmakuEpisodeBinding(
                sourceId = ALL_SOURCES_SENTINEL,
                itemId = "",
                updatedAtMs = nowMillis(),
                manual = true,
                explicitlyEmpty = true,
                originKind = MatchOriginKind.MANUAL.name,
            ),
            mediaKeyForIndex = mediaKeyForIndex,
        )
    }

    suspend fun clearDomainExplicitEmpty(mediaCacheKey: String) {
        clearEpisode(ALL_SOURCES_SENTINEL, mediaCacheKey)
    }

    suspend fun loadEpisode(sourceId: String, mediaCacheKey: String): DanmakuEpisodeBinding? {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return null
        val ck = compositeKey(sourceId, mediaCacheKey)
        val entry = loadAllEpisodes()[ck] ?: return null
        if (isExpired(entry.isManualOrEmpty, entry.expiresAtMs, nowMillis())) {
            clearEpisode(sourceId, mediaCacheKey)
            return null
        }
        return entry
    }

    suspend fun saveEpisode(
        sourceId: String,
        mediaCacheKey: String,
        binding: DanmakuEpisodeBinding,
        ttlMillis: Long? = null,
        mediaKeyForIndex: String? = null,
        folderCacheKeyForIndex: String? = null,
    ) {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return
        val ck = compositeKey(sourceId, mediaCacheKey)
        mutex.withLock {
            val map = loadAllEpisodes().toMutableMap()
            val existing = map[ck]
            if (existing != null && existing.isManualOrEmpty && !binding.isManualOrEmpty) return@withLock
            val effectiveExpires = if (binding.isManualOrEmpty) {
                null
            } else {
                binding.expiresAtMs ?: (nowMillis() + (ttlMillis ?: DEFAULT_AUTO_TTL_MS))
            }
            val effectiveOffset = normalizeEpisodeOffset(binding.userTimeOffsetSec)
                ?: if (existing != null && existing.itemId == binding.itemId) normalizeEpisodeOffset(existing.userTimeOffsetSec) else null
            map[ck] = binding.copy(
                sourceId = sourceId,
                expiresAtMs = effectiveExpires,
                userTimeOffsetSec = effectiveOffset,
            )
            // 若用户手动绑定具体弹幕源，自动解除域级置空哨兵
            if (sourceId != ALL_SOURCES_SENTINEL && binding.manual && !binding.explicitlyEmpty) {
                map.remove(compositeKey(ALL_SOURCES_SENTINEL, mediaCacheKey))
            }
            val trimmed = if (map.size > MAX_EPISODES) {
                map.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_EPISODES).associate { it.key to it.value }
            } else {
                map
            }
            kvStore.putString(KEY_EPISODES, json.encodeToString(epSerializer, trimmed))
        }
        if (!mediaKeyForIndex.isNullOrBlank()) {
            linkMediaIndex(mediaKeyForIndex, mediaCacheKey, folderCacheKeyForIndex)
        }
    }

    suspend fun updateEpisodeOffset(
        sourceId: String,
        mediaCacheKey: String,
        offsetSec: Double?,
    ) {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return
        val normalized = normalizeEpisodeOffset(offsetSec)
        val ck = compositeKey(sourceId, mediaCacheKey)
        mutex.withLock {
            val map = loadAllEpisodes().toMutableMap()
            val existing = map[ck] ?: return@withLock
            if (existing.explicitlyEmpty || existing.itemId.isBlank()) return@withLock
            if (existing.userTimeOffsetSec == normalized) return@withLock
            map[ck] = existing.copy(
                userTimeOffsetSec = normalized,
                updatedAtMs = nowMillis(),
            )
            kvStore.putString(KEY_EPISODES, json.encodeToString(epSerializer, map))
        }
    }

    suspend fun clearEpisode(sourceId: String, mediaCacheKey: String) {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return
        val ck = compositeKey(sourceId, mediaCacheKey)
        mutex.withLock {
            val map = loadAllEpisodes().toMutableMap()
            if (map.remove(ck) != null) {
                kvStore.putString(KEY_EPISODES, json.encodeToString(epSerializer, map))
            }
        }
    }

    suspend fun clearAllSourcesForMedia(mediaCacheKey: String) {
        if (mediaCacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAllEpisodes().toMutableMap()
            val before = map.size
            map.keys.removeAll { it.substringAfter('|', "") == mediaCacheKey }
            if (map.size != before) {
                kvStore.putString(KEY_EPISODES, json.encodeToString(epSerializer, map))
            }
        }
    }

    suspend fun loadFolder(sourceId: String, folderCacheKey: String): DanmakuFolderBinding? {
        if (sourceId.isBlank() || folderCacheKey.isBlank()) return null
        val ck = compositeKey(sourceId, folderCacheKey)
        val entry = loadAllFolders()[ck] ?: return null
        if (isExpired(entry.manual, entry.expiresAt, nowMillis())) {
            clearFolderIfAuto(sourceId, folderCacheKey)
            return null
        }
        return entry
    }

    suspend fun saveFolder(
        sourceId: String,
        folderCacheKey: String,
        binding: DanmakuFolderBinding,
        ttlMillis: Long? = null,
    ) {
        if (sourceId.isBlank() || folderCacheKey.isBlank() || binding.seriesId.isBlank()) return
        val ck = compositeKey(sourceId, folderCacheKey)
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[ck]
            if (existing != null && existing.manual && !binding.manual) return@withLock
            val now = nowMillis()
            val effectiveExpires = if (binding.manual) null else binding.expiresAt ?: (now + (ttlMillis ?: DEFAULT_AUTO_TTL_MS))
            map[ck] = binding.copy(
                sourceId = sourceId,
                updatedAtMs = if (binding.updatedAtMs > 0L) binding.updatedAtMs else now,
                expiresAt = effectiveExpires,
            )
            val trimmed = if (map.size > MAX_FOLDERS) {
                map.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_FOLDERS).associate { it.key to it.value }
            } else {
                map
            }
            kvStore.putString(KEY_FOLDERS, json.encodeToString(folderSerializer, trimmed))
        }
    }

    suspend fun clearFolderIfAuto(sourceId: String, folderCacheKey: String) {
        if (sourceId.isBlank() || folderCacheKey.isBlank()) return
        val ck = compositeKey(sourceId, folderCacheKey)
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val existing = map[ck] ?: return@withLock
            if (existing.manual) return@withLock
            map.remove(ck)
            kvStore.putString(KEY_FOLDERS, json.encodeToString(folderSerializer, map))
        }
    }

    suspend fun clearAllAutoFoldersForKey(folderCacheKey: String) {
        if (folderCacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAllFolders().toMutableMap()
            val before = map.size
            map.entries.removeAll { (k, v) -> k.substringAfter('|', "") == folderCacheKey && !v.manual }
            if (map.size != before) {
                kvStore.putString(KEY_FOLDERS, json.encodeToString(folderSerializer, map))
            }
        }
    }

    suspend fun linkMediaIndex(
        mediaKey: String,
        mediaCacheKey: String?,
        folderCacheKey: String?,
    ) {
        if (mediaKey.isBlank() || (mediaCacheKey.isNullOrBlank() && folderCacheKey.isNullOrBlank())) return
        mutex.withLock {
            val idx = loadIndexLocked().toMutableMap()
            val prev = idx[mediaKey] ?: MediaIndexEntry()
            val next = MediaIndexEntry(
                mediaCacheKeys = if (mediaCacheKey.isNullOrBlank()) prev.mediaCacheKeys else prev.mediaCacheKeys + mediaCacheKey,
                folderCacheKeys = if (folderCacheKey.isNullOrBlank()) prev.folderCacheKeys else prev.folderCacheKeys + folderCacheKey,
            )
            if (next == prev && mediaKey in idx) return@withLock
            idx[mediaKey] = next
            val trimmed = if (idx.size > MAX_INDEXED_MEDIA) {
                idx.entries.drop(idx.size - MAX_INDEXED_MEDIA).associate { it.key to it.value }
            } else {
                idx
            }
            kvStore.putString(KEY_MEDIA_INDEX, json.encodeToString(indexSerializer, trimmed))
        }
    }

    suspend fun onMediaHistoryRemoved(mediaKey: String) {
        if (mediaKey.isBlank()) return
        val (keysToClear, unsharedFolders) = mutex.withLock {
            val idx = loadIndexLocked().toMutableMap()
            val removed = idx.remove(mediaKey)
            if (removed != null) {
                kvStore.putString(KEY_MEDIA_INDEX, json.encodeToString(indexSerializer, idx))
                val stillReferenced = idx.values.flatMapTo(HashSet()) { it.folderCacheKeys }
                val unshared = removed.folderCacheKeys.filterTo(LinkedHashSet()) { it !in stillReferenced }
                (removed.mediaCacheKeys + mediaKey) to unshared
            } else {
                setOf(mediaKey) to emptySet<String>()
            }
        }
        keysToClear.forEach { clearAllSourcesForMedia(it) }
        unsharedFolders.forEach { clearAllAutoFoldersForKey(it) }
    }

    suspend fun exportBackupJson(): String = mutex.withLock {
        val payload = DanmakuBindingBackupPayload(
            schemaVersion = 1,
            episodeBindings = loadAllEpisodes(),
            folderBindings = loadAllFolders(),
        )
        json.encodeToString(DanmakuBindingBackupPayload.serializer(), payload)
    }

    /** 按 `(sourceId, key)` 合并恢复绑定（保留较新或手动记录，绝不整串覆写其他源）。 */
    suspend fun mergeImportBackupJson(raw: String) {
        if (raw.isBlank()) return
        val incoming = runCatching { json.decodeFromString(DanmakuBindingBackupPayload.serializer(), raw) }.getOrNull() ?: return
        mutex.withLock {
            if (incoming.episodeBindings.isNotEmpty()) {
                val merged = loadAllEpisodes().toMutableMap()
                for ((k, v) in incoming.episodeBindings) {
                    val prev = merged[k]
                    val protectLocalManual = prev != null && prev.isManualOrEmpty && !v.isManualOrEmpty
                    if (!protectLocalManual && (prev == null || v.updatedAtMs >= prev.updatedAtMs || (v.isManualOrEmpty && !prev.isManualOrEmpty))) {
                        merged[k] = v.copy(userTimeOffsetSec = normalizeEpisodeOffset(v.userTimeOffsetSec))
                    }
                }
                val trimmed = if (merged.size > MAX_EPISODES) {
                    merged.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_EPISODES).associate { it.key to it.value }
                } else merged
                kvStore.putString(KEY_EPISODES, json.encodeToString(epSerializer, trimmed))
            }
            if (incoming.folderBindings.isNotEmpty()) {
                val merged = loadAllFolders().toMutableMap()
                for ((k, v) in incoming.folderBindings) {
                    val prev = merged[k]
                    val protectLocalManual = prev != null && prev.manual && !v.manual
                    if (!protectLocalManual && (prev == null || v.updatedAtMs >= prev.updatedAtMs || (v.manual && !prev.manual))) {
                        merged[k] = v
                    }
                }
                val trimmed = if (merged.size > MAX_FOLDERS) {
                    merged.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_FOLDERS).associate { it.key to it.value }
                } else merged
                kvStore.putString(KEY_FOLDERS, json.encodeToString(folderSerializer, trimmed))
            }
        }
    }

    private suspend fun loadAllEpisodes(): Map<String, DanmakuEpisodeBinding> {
        val raw = kvStore.getString(KEY_EPISODES) ?: return emptyMap()
        return runCatching { json.decodeFromString(epSerializer, raw) }.getOrDefault(emptyMap())
    }

    private suspend fun loadAllFolders(): Map<String, DanmakuFolderBinding> {
        val raw = kvStore.getString(KEY_FOLDERS) ?: return emptyMap()
        return runCatching { json.decodeFromString(folderSerializer, raw) }.getOrDefault(emptyMap())
    }

    private suspend fun loadIndexLocked(): Map<String, MediaIndexEntry> {
        val raw = kvStore.getString(KEY_MEDIA_INDEX) ?: return emptyMap()
        return runCatching { json.decodeFromString(indexSerializer, raw) }.getOrDefault(emptyMap())
    }

    companion object {
        private const val KEY_EPISODES = "danmaku_episode_bindings_v1"
        private const val KEY_FOLDERS = "danmaku_folder_bindings_v1"
        private const val KEY_MEDIA_INDEX = "danmaku_media_index_v1"
        private const val MAX_EPISODES = 300
        private const val MAX_FOLDERS = 200
        private const val MAX_INDEXED_MEDIA = 400
        const val DEFAULT_AUTO_TTL_MS = 14L * 24L * 60L * 60L * 1_000L
        const val SHORT_AUTO_TTL_MS = 24L * 60L * 60L * 1_000L

        internal fun isExpired(isManualOrEmpty: Boolean, expiresAtMs: Long?, nowMs: Long): Boolean =
            !isManualOrEmpty && expiresAtMs != null && nowMs > expiresAtMs

        internal fun normalizeEpisodeOffset(offsetSec: Double?): Double? {
            if (offsetSec == null || !offsetSec.isFinite()) return null
            val clamped = offsetSec.coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX)
            return if (abs(clamped) < OFFSET_ZERO_EPSILON) 0.0 else clamped
        }

        private const val OFFSET_ZERO_EPSILON = 0.05
    }
}
