package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * 目录级核心播放偏好（严守 UG-05：仅含核心播放参数，绝不混入弹幕/评论字段）。
 */
data class FolderPlaybackPrefs(
    val folderKey: String,
    val introSkipSec: Int? = null,
    val outroSkipSec: Int? = null,
    val audioTrackSignature: String? = null,
    val subtitleTrackSignature: String? = null,
    val subDelayMs: Int? = null,
    val aspectMode: String? = null,
    val updatedAt: Long = 0L,
) {
    fun isEffectivelyEmpty(): Boolean =
        introSkipSec == null &&
            outroSkipSec == null &&
            audioTrackSignature == null &&
            subtitleTrackSignature == null &&
            subDelayMs == null &&
            aspectMode == null
}

object FolderPlaybackPrefBounds {
    const val MIN_SKIP_SEC: Int = 1
    const val MAX_SKIP_SEC: Int = 600
    const val MIN_SUB_DELAY_MS: Int = -30_000
    const val MAX_SUB_DELAY_MS: Int = 30_000
    const val MAX_SIGNATURE_LEN: Int = 128
    const val MAX_ASPECT_LEN: Int = 32
    const val MAX_FOLDER_KEY_LEN: Int = 512

    fun sanitize(raw: FolderPlaybackPrefs): FolderPlaybackPrefs? {
        val cleanKey = FolderKeyResolver.sanitizeFolderKey(raw.folderKey) ?: return null
        return FolderPlaybackPrefs(
            folderKey = cleanKey,
            introSkipSec = raw.introSkipSec?.takeIf { it in MIN_SKIP_SEC..MAX_SKIP_SEC },
            outroSkipSec = raw.outroSkipSec?.takeIf { it in MIN_SKIP_SEC..MAX_SKIP_SEC },
            audioTrackSignature = raw.audioTrackSignature?.trim()?.take(MAX_SIGNATURE_LEN)?.takeIf { it.isNotEmpty() },
            subtitleTrackSignature = raw.subtitleTrackSignature?.trim()?.take(MAX_SIGNATURE_LEN)?.takeIf { it.isNotEmpty() },
            subDelayMs = raw.subDelayMs?.coerceIn(MIN_SUB_DELAY_MS, MAX_SUB_DELAY_MS),
            aspectMode = raw.aspectMode?.trim()?.take(MAX_ASPECT_LEN)?.takeIf { it.isNotEmpty() },
            updatedAt = raw.updatedAt.coerceAtLeast(0L),
        )
    }
}

/**
 * 跨协议脱敏目录键解析器：
 * - 统一用于播放期记忆、目录设置与删除媒体源级联清理；
 * - 严格剥离凭据、query 与 fragment；外部 Intent 恒返回 `null`（绝不落盘）。
 */
object FolderKeyResolver {
    private val VALID_PREFIXES = listOf("webdav:", "smb:", "local:saf:", "local:path:")
    private val MULTI_SLASH = Regex("/+")

    fun webDavPrefix(connectionId: String): String = "webdav:${connectionId.trim()}:"

    fun smbPrefix(connectionId: String): String = "smb:${connectionId.trim()}:"

    fun localPrefixForSourceId(itemId: String): String? {
        val clean = itemId.trim().substringBefore('?').substringBefore('#')
        if (clean.isEmpty()) return null
        val treeIdx = clean.indexOf("/tree/")
        if (clean.startsWith("content://", ignoreCase = true) && treeIdx >= 0) {
            val encodedTreeId = clean.substring(treeIdx + 6)
                .substringBefore("/document/")
                .trim('/')
            val treeId = decodeUrlComponentPreservingPlus(encodedTreeId).trim()
            if (treeId.isEmpty()) return null
            return "local:saf:$treeId:"
        }
        val fsPath = when {
            clean.startsWith("file://", ignoreCase = true) -> decodeUrlComponentPreservingPlus(clean.removePrefix("file://"))
            clean.startsWith("/") -> clean
            else -> return null
        }
        val collapsed = MULTI_SLASH.replace(fsPath.replace('\\', '/'), "/")
        val normalizedPath = if (collapsed == "/") "/" else collapsed.trimEnd('/')
        if (normalizedPath.isEmpty()) return null
        return "local:path:$normalizedPath"
    }

    fun resolveForMedia(
        mediaKey: String,
        sourceKind: MediaSourceKind,
        fallbackUrl: String? = null,
    ): String? {
        if (sourceKind == MediaSourceKind.EXTERNAL) return null
        val key = mediaKey.trim()
        if (key.isEmpty()) return null
        return when (sourceKind) {
            MediaSourceKind.WEBDAV -> resolveConnectionPathKey(key, "webdav:")
            MediaSourceKind.SMB -> resolveConnectionPathKey(key, "smb:")
            MediaSourceKind.LOCAL -> resolveLocalFolderKey(key, fallbackUrl)
            MediaSourceKind.EXTERNAL -> null
        }?.let(::sanitizeFolderKey)
    }

    fun sanitizeFolderKey(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > FolderPlaybackPrefBounds.MAX_FOLDER_KEY_LEN) return null
        if (VALID_PREFIXES.none { trimmed.startsWith(it) }) return null
        if (trimmed.any { it == '?' || it == '#' || it == '\r' || it == '\n' || it == '\u0000' }) return null
        if (trimmed.contains("://")) return null
        return trimmed
    }

    private fun resolveConnectionPathKey(mediaKey: String, prefix: String): String? {
        if (!mediaKey.startsWith(prefix)) return null
        val rest = mediaKey.removePrefix(prefix)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val connId = rest.substring(0, sep).trim()
        val rawPath = rest.substring(sep + 1)
            .substringBefore('?')
            .substringBefore('#')
        if (connId.isEmpty() || rawPath.isEmpty()) return null
        val parent = normalizeParentPath(rawPath)
        return "$prefix$connId:$parent"
    }

    private fun resolveLocalFolderKey(mediaKey: String, fallbackUrl: String?): String? {
        val raw = if (mediaKey.startsWith("local:")) {
            mediaKey.removePrefix("local:")
        } else {
            fallbackUrl.orEmpty()
        }.trim().substringBefore('?').substringBefore('#')
        if (raw.isEmpty()) return null

        val treeIdx = raw.indexOf("/tree/")
        val docIdx = raw.indexOf("/document/")
        if (treeIdx >= 0 && docIdx > treeIdx) {
            val encodedTreeId = raw.substring(treeIdx + 6, docIdx).trim('/')
            val encodedDocId = raw.substring(docIdx + 10).trim('/')
            val treeId = decodeUrlComponentPreservingPlus(encodedTreeId).trim()
            val docId = decodeUrlComponentPreservingPlus(encodedDocId).trim()
            if (treeId.isEmpty() || docId.isEmpty()) return null
            val parentDoc = parentOfSafDocumentId(docId)
            return "local:saf:$treeId:$parentDoc"
        }

        val fsPath = when {
            raw.startsWith("file://", ignoreCase = true) -> decodeUrlComponentPreservingPlus(raw.removePrefix("file://"))
            raw.startsWith("/") -> raw
            else -> return null
        }
        val parent = normalizeParentPath(fsPath)
        return "local:path:$parent"
    }

    private fun parentOfSafDocumentId(docId: String): String {
        val clean = docId.trimEnd('/')
        val slash = clean.lastIndexOf('/')
        if (slash > 0) return clean.substring(0, slash)
        val colon = clean.lastIndexOf(':')
        if (colon >= 0) return clean.substring(0, colon + 1)
        return ""
    }

    private fun normalizeParentPath(rawPath: String): String {
        val normalized = MULTI_SLASH.replace(rawPath.replace('\\', '/'), "/").trimEnd('/')
        val slash = normalized.lastIndexOf('/')
        return if (slash <= 0) "/" else normalized.substring(0, slash)
    }
}

interface FolderPlaybackPrefsRepository {
    val changeVersion: StateFlow<Long>
    suspend fun get(folderKey: String, historyEnabled: Boolean = true): FolderPlaybackPrefs?
    suspend fun listAll(historyEnabled: Boolean = true): List<FolderPlaybackPrefs>
    suspend fun upsert(prefs: FolderPlaybackPrefs, historyEnabled: Boolean = true)
    suspend fun upsertAllIfNewer(items: List<FolderPlaybackPrefs>, historyEnabled: Boolean = true)
    suspend fun delete(folderKey: String)
    suspend fun deleteByPrefix(prefix: String)
    suspend fun deleteAll()
}

class FolderPlaybackPrefsRepositoryImpl internal constructor(
    private val databaseAccessor: DatabaseAccessor,
) : FolderPlaybackPrefsRepository {

    private val _changeVersion = MutableStateFlow(0L)
    override val changeVersion: StateFlow<Long> = _changeVersion.asStateFlow()

    override suspend fun get(folderKey: String, historyEnabled: Boolean): FolderPlaybackPrefs? {
        if (!historyEnabled) return null
        val cleanKey = FolderKeyResolver.sanitizeFolderKey(folderKey) ?: return null
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.folder_playback_prefsQueries.getByFolderKey(cleanKey).executeAsOneOrNull()?.toDomain()
            }
        }
    }

    override suspend fun listAll(historyEnabled: Boolean): List<FolderPlaybackPrefs> {
        if (!historyEnabled) return emptyList()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.folder_playback_prefsQueries.listAll().executeAsList().map { it.toDomain() }
            }
        }
    }

    override suspend fun upsert(prefs: FolderPlaybackPrefs, historyEnabled: Boolean) {
        if (!historyEnabled) return
        val sanitized = FolderPlaybackPrefBounds.sanitize(prefs) ?: return
        val effectiveUpdatedAt = sanitized.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val q = db.folder_playback_prefsQueries
                db.transaction {
                    if (sanitized.isEffectivelyEmpty()) {
                        q.deleteByFolderKey(sanitized.folderKey)
                    } else {
                        q.upsertUpdate(
                            intro_skip_sec = sanitized.introSkipSec?.toLong(),
                            outro_skip_sec = sanitized.outroSkipSec?.toLong(),
                            audio_track_signature = sanitized.audioTrackSignature,
                            subtitle_track_signature = sanitized.subtitleTrackSignature,
                            sub_delay_ms = sanitized.subDelayMs?.toLong(),
                            aspect_mode = sanitized.aspectMode,
                            updated_at = effectiveUpdatedAt,
                            folder_key = sanitized.folderKey,
                        )
                        q.upsertInsertIfAbsent(
                            folder_key = sanitized.folderKey,
                            intro_skip_sec = sanitized.introSkipSec?.toLong(),
                            outro_skip_sec = sanitized.outroSkipSec?.toLong(),
                            audio_track_signature = sanitized.audioTrackSignature,
                            subtitle_track_signature = sanitized.subtitleTrackSignature,
                            sub_delay_ms = sanitized.subDelayMs?.toLong(),
                            aspect_mode = sanitized.aspectMode,
                            updated_at = effectiveUpdatedAt,
                        )
                    }
                }
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun upsertAllIfNewer(items: List<FolderPlaybackPrefs>, historyEnabled: Boolean) {
        if (!historyEnabled || items.isEmpty()) return
        val sanitizedItems = items.mapNotNull(FolderPlaybackPrefBounds::sanitize)
            .filterNot(FolderPlaybackPrefs::isEffectivelyEmpty)
        if (sanitizedItems.isEmpty()) return
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val q = db.folder_playback_prefsQueries
                db.transaction {
                    for (item in sanitizedItems) {
                        val ts = item.updatedAt.coerceAtLeast(0L)
                        q.upsertUpdateIfNewer(
                            intro_skip_sec = item.introSkipSec?.toLong(),
                            outro_skip_sec = item.outroSkipSec?.toLong(),
                            audio_track_signature = item.audioTrackSignature,
                            subtitle_track_signature = item.subtitleTrackSignature,
                            sub_delay_ms = item.subDelayMs?.toLong(),
                            aspect_mode = item.aspectMode,
                            updated_at = ts,
                            folder_key = item.folderKey,
                        )
                        q.upsertInsertIfAbsent(
                            folder_key = item.folderKey,
                            intro_skip_sec = item.introSkipSec?.toLong(),
                            outro_skip_sec = item.outroSkipSec?.toLong(),
                            audio_track_signature = item.audioTrackSignature,
                            subtitle_track_signature = item.subtitleTrackSignature,
                            sub_delay_ms = item.subDelayMs?.toLong(),
                            aspect_mode = item.aspectMode,
                            updated_at = ts,
                        )
                    }
                }
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun delete(folderKey: String) {
        val cleanKey = FolderKeyResolver.sanitizeFolderKey(folderKey) ?: return
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.folder_playback_prefsQueries.deleteByFolderKey(cleanKey)
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun deleteByPrefix(prefix: String) {
        val cleanPrefix = prefix.trim()
        if (cleanPrefix.isEmpty()) return
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.folder_playback_prefsQueries.deleteByPrefix(cleanPrefix)
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun deleteAll() {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.folder_playback_prefsQueries.deleteAll()
            }
        }
        _changeVersion.update { it + 1L }
    }

    internal fun notifyExternalChange() {
        _changeVersion.update { it + 1L }
    }

    companion object {
        @Volatile
        private var instance: FolderPlaybackPrefsRepositoryImpl? = null

        fun get(context: Context): FolderPlaybackPrefsRepositoryImpl =
            instance ?: synchronized(this) {
                instance ?: FolderPlaybackPrefsRepositoryImpl(UvuDatabaseProvider.accessor(context.applicationContext))
                    .also { instance = it }
            }

        internal fun notifyDatabaseSwitched() {
            instance?.notifyExternalChange()
        }
    }
}

private fun FolderPlaybackPrefsEntity.toDomain(): FolderPlaybackPrefs = FolderPlaybackPrefs(
    folderKey = folder_key,
    introSkipSec = intro_skip_sec?.toInt(),
    outroSkipSec = outro_skip_sec?.toInt(),
    audioTrackSignature = audio_track_signature,
    subtitleTrackSignature = subtitle_track_signature,
    subDelayMs = sub_delay_ms?.toInt(),
    aspectMode = aspect_mode,
    updatedAt = updated_at,
)
