package io.github.beingnoability.uvuplayer.plugin

import io.github.beingnoability.uvuplayer.bangumi.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.danmakuManualCacheKey
import io.github.beingnoability.uvuplayer.domain.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.MediaMetadataPriorityTier
import io.github.beingnoability.uvuplayer.extension.PREFIX_HASH_MAX_BYTES
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag

/**
 * 单集身份与目录上下文协调器：
 * 统一解析清洗后的文件名、逻辑目录信号、SPI v1 开放 [PlaybackMetadataBag.externalIds]、
 * 惰性 16 MiB 前缀哈希、单集/目录缓存键与兄弟文件列表语义变更判定，供弹幕与评论两大子功能共享。
 */
internal class EpisodeIdentityCoordinator(
    private val session: ExtensionPlayerSession,
) {
    val cleanedFileName: String = session.media.fileName
        .takeIf { it.isNotBlank() }
        ?: decodeUrlComponentPreservingPlus(
            session.media.urlOrPath.substringBefore('#').substringBefore('?').substringAfterLast('/'),
        )

    @Volatile
    var currentSignals: MediaIdentitySignals = MediaIdentityParser.parse(
        fileName = cleanedFileName,
        logicalPath = session.media.logicalPath,
        siblingFileNames = session.media.siblingFileNames,
    )
        private set

    val folderCacheKey: String? = buildScopedFolderCacheKey(
        sourceScope = resolveSourceScope(session.media.sourceProviderId, session.media.mediaKey),
        normalizedParentDir = currentSignals.normalizedParentDir,
    )

    val metadataBag: PlaybackMetadataBag
        get() = session.media.metadataBag

    val attributionCacheKey: String
        get() = session.media.stableRemoteKey ?: session.media.mediaKey

    val episodeOffsetHint: Long
        get() = metadataBag.episodeOffset?.toLong() ?: 0L

    fun resolveSeasonHint(signals: MediaIdentitySignals = currentSignals): Int? =
        metadataBag.seriesTitle?.let(MediaIdentityParser::extractExplicitSeason)
            ?: signals.seasonHint
            ?: MediaIdentityParser.extractExplicitSeason(cleanedFileName)
            ?: EpisodeNumberExtractor.extractSeason(cleanedFileName)

    fun resolveEpisodeHint(signals: MediaIdentitySignals = currentSignals): Int? =
        if (signals.isSpecial || signals.episodeDecimalHint != null) {
            null
        } else {
            metadataBag.episodeNumber?.takeIf { it > 0 }
                ?: signals.episodeHint
                ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)
        }

    fun resolveLocalNumericEpisode(signals: MediaIdentitySignals = currentSignals): Int? =
        metadataBag.episodeNumber?.takeIf { it > 0 }
            ?: signals.episodeHint?.takeIf { it > 0 }
            ?: EpisodeNumberExtractor.extractEpisode(cleanedFileName)?.takeIf { it > 0 }

    fun updateSiblingsAndCheckSemanticChange(
        updatedSiblings: List<String>,
        hasDanmakuEntries: Boolean,
        attributionConflict: Boolean,
    ): Boolean {
        val prev = currentSignals
        val next = MediaIdentityParser.parse(
            fileName = cleanedFileName,
            logicalPath = session.media.logicalPath,
            siblingFileNames = updatedSiblings,
        )
        currentSignals = next
        val nextSiblingMin = next.siblingMinEpisode
        return (nextSiblingMin != null && nextSiblingMin > 1 && nextSiblingMin != prev.siblingMinEpisode) ||
            (next.isHeterogeneousFolder != prev.isHeterogeneousFolder) ||
            (!hasDanmakuEntries && next.regularSiblingCount != prev.regularSiblingCount) ||
            attributionConflict
    }

    suspend fun computeLazyHash(): Pair<Long, String>? {
        val result = session.media.computePrefixMd5AndSize(PREFIX_HASH_MAX_BYTES) ?: return null
        return if (result.sizeBytes > 0L && result.prefixMd5Hex.isNotBlank()) {
            result.sizeBytes to result.prefixMd5Hex
        } else {
            null
        }
    }

    fun directMatchCacheKey(): String? = danmakuManualCacheKey(
        isMediaServer = false,
        recordKey = session.media.mediaKey,
        stableRemoteKey = session.media.stableRemoteKey,
        fileHash = null,
    )

    /** 兜底单集键：本地文件无法计算前缀哈希（或首次快速检查置空标记）时使用的稳定媒体键。 */
    fun fallbackMatchCacheKey(): String? = session.media.mediaKey.takeIf { it.isNotBlank() }

    suspend fun resolveMatchCacheKey(hashValue: String? = null): String? {
        val resolvedHash = if (session.media.stableRemoteKey == null) {
            hashValue ?: computeLazyHash()?.second
        } else {
            hashValue
        }
        return danmakuManualCacheKey(
            isMediaServer = false,
            recordKey = session.media.mediaKey,
            stableRemoteKey = session.media.stableRemoteKey,
            fileHash = resolvedHash,
        )
    }

    suspend fun resolvePersistentMatchCacheKey(hashValue: String? = null): String? =
        resolveMatchCacheKey(hashValue) ?: fallbackMatchCacheKey()

    private fun resolveSourceScope(providerId: String?, mediaKey: String): String {
        val prefix = providerId?.trim()?.uppercase().orEmpty()
        if (mediaKey.startsWith("webdav:", ignoreCase = true) || mediaKey.startsWith("smb:", ignoreCase = true)) {
            val parts = mediaKey.split(':')
            if (parts.size >= 2 && parts[1].isNotBlank()) {
                return "${parts[0].uppercase()}:${parts[1]}"
            }
        }
        return prefix.ifBlank { "DEFAULT" }
    }
}

internal fun resolveMetadataMatchTier(
    hasManualBinding: Boolean,
    metadataBag: PlaybackMetadataBag,
    hasFilePrefixHash: Boolean,
): MediaMetadataPriorityTier = when {
    hasManualBinding -> MediaMetadataPriorityTier.USER_MANUAL_BINDING
    metadataBag.hasStructuredIdentifiers -> MediaMetadataPriorityTier.EXTERNAL_PLUGIN_METADATA
    hasFilePrefixHash -> MediaMetadataPriorityTier.FILE_PREFIX_HASH
    else -> MediaMetadataPriorityTier.FILENAME_PATTERN
}

internal fun shouldPreferManualMatchCacheEntry(
    cachedEntry: ManualMatchCacheEntry,
    metadataBag: PlaybackMetadataBag,
): Boolean = cachedEntry.isManual || !metadataBag.hasStructuredIdentifiers

internal fun shouldSuppressAutoManualMatch(
    metadataBag: PlaybackMetadataBag,
    attribution: CommentAttributionResult?,
): Boolean {
    if (metadataBag.hasStructuredIdentifiers) return true
    val source = attribution?.source ?: return false
    return attribution.subjectId != null && source in setOf(
        CommentAttributionSource.MANUAL_OVERRIDE,
        CommentAttributionSource.EXTERNAL_METADATA,
        CommentAttributionSource.LOCAL_CACHE,
    )
}
