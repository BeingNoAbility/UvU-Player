package io.github.beingnoability.uvuplayer.backup

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefBounds
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import kotlinx.serialization.Serializable

/**
 * `.uvubak`（保持 `schemaVersion = 1` 双向兼容）v1.3 扩展载荷：目录级核心播放偏好。
 * 严守 UG-05：仅含核心播放参数，绝不混入弹幕/评论或备份同步凭据。
 */
@Serializable
data class BackupFolderPlaybackPrefV1(
    val folderKey: String,
    val introSkipSec: Int? = null,
    val outroSkipSec: Int? = null,
    val audioTrackSignature: String? = null,
    val subtitleTrackSignature: String? = null,
    val subDelayMs: Int? = null,
    val aspectMode: String? = null,
    val updatedAt: Long = 0L,
)

internal fun parseStereoDownmixMode(raw: String, fallback: StereoDownmixMode): StereoDownmixMode =
    runCatching { StereoDownmixMode.valueOf(raw) }.getOrDefault(fallback)

internal suspend fun exportFolderPlaybackPrefsForBackup(
    repository: FolderPlaybackPrefsRepository?,
    recordPlaybackHistory: Boolean,
): List<BackupFolderPlaybackPrefV1> {
    if (!recordPlaybackHistory || repository == null) return emptyList()
    return runSuspendCatching {
        repository.listAll(historyEnabled = true).mapNotNull { pref ->
            val clean = FolderPlaybackPrefBounds.sanitize(pref) ?: return@mapNotNull null
            if (clean.isEffectivelyEmpty()) return@mapNotNull null
            BackupFolderPlaybackPrefV1(
                folderKey = clean.folderKey,
                introSkipSec = clean.introSkipSec,
                outroSkipSec = clean.outroSkipSec,
                audioTrackSignature = clean.audioTrackSignature,
                subtitleTrackSignature = clean.subtitleTrackSignature,
                subDelayMs = clean.subDelayMs,
                aspectMode = clean.aspectMode,
                updatedAt = clean.updatedAt,
            )
        }
    }.getOrDefault(emptyList())
}

internal suspend fun importFolderPlaybackPrefsFromBackup(
    repository: FolderPlaybackPrefsRepository?,
    entries: List<BackupFolderPlaybackPrefV1>,
    recordPlaybackHistory: Boolean,
): Int {
    if (!recordPlaybackHistory || repository == null || entries.isEmpty()) return 0
    val domainEntries = entries.mapNotNull { item ->
        FolderPlaybackPrefBounds.sanitize(
            FolderPlaybackPrefs(
                folderKey = item.folderKey,
                introSkipSec = item.introSkipSec,
                outroSkipSec = item.outroSkipSec,
                audioTrackSignature = item.audioTrackSignature,
                subtitleTrackSignature = item.subtitleTrackSignature,
                subDelayMs = item.subDelayMs,
                aspectMode = item.aspectMode,
                updatedAt = item.updatedAt,
            ),
        )?.takeUnless(FolderPlaybackPrefs::isEffectivelyEmpty)
    }
    if (domainEntries.isEmpty()) return 0
    return runSuspendCatching {
        repository.upsertAllIfNewer(domainEntries, historyEnabled = true)
        domainEntries.size
    }.getOrDefault(0)
}
