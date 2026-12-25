package io.github.beingnoability.uvuplayer.ext.comment.android

import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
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

internal const val COMMENT_ALL_SOURCES_SENTINEL: String = "*"

internal class FileCommentKeyValueStore(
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
data class CommentEpisodeBinding(
    val sourceId: String,
    val subjectId: String,
    val subjectTitle: String = "",
    val episodeId: String? = null,
    val episodeSort: Double? = null,
    val episodeTitle: String? = null,
    val manual: Boolean = false,
    val explicitlyEmpty: Boolean = false,
    val updatedAtMs: Long,
    val expiresAtMs: Long? = null,
) {
    val isManualOrEmpty: Boolean get() = manual || explicitlyEmpty
}

@Serializable
data class CommentBindingBackupPayload(
    val schemaVersion: Int = 1,
    val bindings: Map<String, CommentEpisodeBinding> = emptyMap(),
)

/**
 * 通用多源评论绑定仓储：
 * - 单集键隔离维度 `(sourceId, mediaCacheKey)`，所有 ID 均为 `String`；
 * - 域级 `MANUAL_EMPTY` 哨兵键 `(*, mediaCacheKey)` 实现 Tier-1 零 HTTP 短路，跨源不复活；
 * - 备份导入按复合键合并。
 */
class CommentBindingStore(
    private val kvStore: SourceKeyValueStore,
    private val nowMillis: () -> Long = ::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), CommentEpisodeBinding.serializer())
    private val indexSerializer = MapSerializer(String.serializer(), MediaIndexEntry.serializer())
    private val mutex = Mutex()

    @Serializable
    private data class MediaIndexEntry(
        val mediaCacheKeys: Set<String> = emptySet(),
    )

    fun compositeKey(sourceId: String, mediaCacheKey: String): String = "$sourceId|$mediaCacheKey"

    suspend fun isDomainExplicitlyEmpty(mediaCacheKey: String): Boolean {
        if (mediaCacheKey.isBlank()) return false
        return load(COMMENT_ALL_SOURCES_SENTINEL, mediaCacheKey)?.explicitlyEmpty == true
    }

    suspend fun saveDomainExplicitEmpty(mediaCacheKey: String, mediaKeyForIndex: String? = null) {
        if (mediaCacheKey.isBlank()) return
        save(
            sourceId = COMMENT_ALL_SOURCES_SENTINEL,
            mediaCacheKey = mediaCacheKey,
            binding = CommentEpisodeBinding(
                sourceId = COMMENT_ALL_SOURCES_SENTINEL,
                subjectId = "",
                manual = true,
                explicitlyEmpty = true,
                updatedAtMs = nowMillis(),
            ),
            mediaKeyForIndex = mediaKeyForIndex,
        )
    }

    suspend fun clearDomainExplicitEmpty(mediaCacheKey: String) {
        clear(COMMENT_ALL_SOURCES_SENTINEL, mediaCacheKey)
    }

    suspend fun load(sourceId: String, mediaCacheKey: String): CommentEpisodeBinding? {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return null
        val ck = compositeKey(sourceId, mediaCacheKey)
        val entry = loadAll()[ck] ?: return null
        if (!entry.isManualOrEmpty && entry.expiresAtMs != null && nowMillis() > entry.expiresAtMs) {
            clear(sourceId, mediaCacheKey)
            return null
        }
        return entry
    }

    suspend fun save(
        sourceId: String,
        mediaCacheKey: String,
        binding: CommentEpisodeBinding,
        ttlMillis: Long? = null,
        mediaKeyForIndex: String? = null,
    ) {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return
        val ck = compositeKey(sourceId, mediaCacheKey)
        mutex.withLock {
            val map = loadAll().toMutableMap()
            val existing = map[ck]
            if (existing != null && existing.isManualOrEmpty && !binding.isManualOrEmpty) return@withLock
            val effectiveExpires = if (binding.isManualOrEmpty) {
                null
            } else {
                binding.expiresAtMs ?: (nowMillis() + (ttlMillis ?: DEFAULT_AUTO_TTL_MS))
            }
            map[ck] = binding.copy(sourceId = sourceId, expiresAtMs = effectiveExpires)
            if (sourceId != COMMENT_ALL_SOURCES_SENTINEL && binding.manual && !binding.explicitlyEmpty) {
                map.remove(compositeKey(COMMENT_ALL_SOURCES_SENTINEL, mediaCacheKey))
            }
            val trimmed = if (map.size > MAX_ENTRIES) {
                map.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_ENTRIES).associate { it.key to it.value }
            } else map
            kvStore.putString(KEY_BINDINGS, json.encodeToString(serializer, trimmed))
        }
        if (!mediaKeyForIndex.isNullOrBlank()) {
            linkMediaIndex(mediaKeyForIndex, mediaCacheKey)
        }
    }

    suspend fun clear(sourceId: String, mediaCacheKey: String) {
        if (sourceId.isBlank() || mediaCacheKey.isBlank()) return
        val ck = compositeKey(sourceId, mediaCacheKey)
        mutex.withLock {
            val map = loadAll().toMutableMap()
            if (map.remove(ck) != null) {
                kvStore.putString(KEY_BINDINGS, json.encodeToString(serializer, map))
            }
        }
    }

    suspend fun clearAllSourcesForMedia(mediaCacheKey: String) {
        if (mediaCacheKey.isBlank()) return
        mutex.withLock {
            val map = loadAll().toMutableMap()
            val before = map.size
            map.keys.removeAll { it.substringAfter('|', "") == mediaCacheKey }
            if (map.size != before) {
                kvStore.putString(KEY_BINDINGS, json.encodeToString(serializer, map))
            }
        }
    }

    private suspend fun linkMediaIndex(mediaKey: String, mediaCacheKey: String) {
        mutex.withLock {
            val idx = loadIndexLocked().toMutableMap()
            val prev = idx[mediaKey] ?: MediaIndexEntry()
            if (mediaCacheKey in prev.mediaCacheKeys) return@withLock
            idx[mediaKey] = MediaIndexEntry(prev.mediaCacheKeys + mediaCacheKey)
            val trimmed = if (idx.size > MAX_INDEX) idx.entries.drop(idx.size - MAX_INDEX).associate { it.key to it.value } else idx
            kvStore.putString(KEY_INDEX, json.encodeToString(indexSerializer, trimmed))
        }
    }

    suspend fun onMediaHistoryRemoved(mediaKey: String) {
        if (mediaKey.isBlank()) return
        val keys = mutex.withLock {
            val idx = loadIndexLocked().toMutableMap()
            val removed = idx.remove(mediaKey)
            if (removed != null) {
                kvStore.putString(KEY_INDEX, json.encodeToString(indexSerializer, idx))
                removed.mediaCacheKeys + mediaKey
            } else {
                setOf(mediaKey)
            }
        }
        keys.forEach { clearAllSourcesForMedia(it) }
    }

    suspend fun exportBackupJson(): String = mutex.withLock {
        json.encodeToString(
            CommentBindingBackupPayload.serializer(),
            CommentBindingBackupPayload(schemaVersion = 1, bindings = loadAll()),
        )
    }

    suspend fun mergeImportBackupJson(raw: String) {
        if (raw.isBlank()) return
        val incoming = runCatching { json.decodeFromString(CommentBindingBackupPayload.serializer(), raw) }.getOrNull() ?: return
        if (incoming.bindings.isEmpty()) return
        mutex.withLock {
            val merged = loadAll().toMutableMap()
            for ((k, v) in incoming.bindings) {
                val prev = merged[k]
                val protectLocalManual = prev != null && prev.isManualOrEmpty && !v.isManualOrEmpty
                if (!protectLocalManual && (prev == null || v.updatedAtMs >= prev.updatedAtMs || (v.isManualOrEmpty && !prev.isManualOrEmpty))) {
                    merged[k] = v
                }
            }
            val trimmed = if (merged.size > MAX_ENTRIES) {
                merged.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_ENTRIES).associate { it.key to it.value }
            } else merged
            kvStore.putString(KEY_BINDINGS, json.encodeToString(serializer, trimmed))
        }
    }

    private suspend fun loadAll(): Map<String, CommentEpisodeBinding> {
        val raw = kvStore.getString(KEY_BINDINGS) ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    private suspend fun loadIndexLocked(): Map<String, MediaIndexEntry> {
        val raw = kvStore.getString(KEY_INDEX) ?: return emptyMap()
        return runCatching { json.decodeFromString(indexSerializer, raw) }.getOrDefault(emptyMap())
    }

    companion object {
        private const val KEY_BINDINGS = "comment_bindings_v1"
        private const val KEY_INDEX = "comment_media_index_v1"
        private const val MAX_ENTRIES = 300
        private const val MAX_INDEX = 400
        const val DEFAULT_AUTO_TTL_MS = 14L * 24L * 60L * 60L * 1_000L
    }
}

internal fun emptyCommentAttributionResult(
    sourceId: String,
    origin: CommentAttributionOrigin,
    confidence: MatchConfidence = MatchConfidence.HIGH,
): CommentAttributionResult = CommentAttributionResult(
    sourceId = sourceId,
    subjectId = null,
    episodeId = null,
    episodeSort = null,
    episodeTitle = null,
    subjectTitle = null,
    origin = origin,
    confidence = confidence,
)

internal fun CommentEpisodeBinding.toCachedAttributionResult(sourceId: String): CommentAttributionResult =
    CommentAttributionResult(
        sourceId = sourceId,
        subjectId = subjectId,
        episodeId = episodeId,
        episodeSort = episodeSort,
        episodeTitle = episodeTitle,
        subjectTitle = subjectTitle.takeIf { it.isNotBlank() },
        origin = if (manual) CommentAttributionOrigin.MANUAL_OVERRIDE else CommentAttributionOrigin.LOCAL_CACHE,
    )

internal fun resolveCommentSeasonHint(
    bag: PlaybackMetadataBag,
    signals: MediaIdentitySignals,
    cleanedFileName: String,
): Int? = bag.seriesTitle?.let(MediaIdentityParser::extractExplicitSeason)
    ?: signals.seasonHint
    ?: MediaIdentityParser.extractExplicitSeason(cleanedFileName)
    ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)

internal fun resolveCommentEpisodeHint(
    bag: PlaybackMetadataBag,
    signals: MediaIdentitySignals,
    cleanedFileName: String,
): Int? {
    if (signals.isSpecial || signals.episodeDecimalHint != null) return null
    return bag.episodeNumber?.takeIf { it > 0 }
        ?: signals.episodeHint
        ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
}

internal fun buildRemoteCommentAttributionContext(
    mediaCacheKey: String,
    cleanedFileName: String,
    signals: MediaIdentitySignals,
    bag: PlaybackMetadataBag,
    busHints: Map<String, String>,
    folderCacheKey: String?,
): CommentAttributionContext {
    val mergedHints = buildMap {
        putAll(busHints)
        if (StandardHintKeys.SERIES_TITLE !in this) {
            bag.seriesTitle?.takeIf { it.isNotBlank() }?.let { put(StandardHintKeys.SERIES_TITLE, it) }
        }
    }
    return CommentAttributionContext(
        mediaCacheKey = mediaCacheKey,
        fileName = cleanedFileName,
        signals = signals,
        episodeHint = resolveCommentEpisodeHint(bag, signals, cleanedFileName),
        seasonHint = resolveCommentSeasonHint(bag, signals, cleanedFileName),
        episodeOffsetHint = bag.episodeOffset?.toLong() ?: 0L,
        externalIds = bag.externalIds,
        externalHints = mergedHints,
        folderCacheKey = folderCacheKey,
    )
}
