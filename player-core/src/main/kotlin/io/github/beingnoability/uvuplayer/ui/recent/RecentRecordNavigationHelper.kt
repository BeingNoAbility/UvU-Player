package io.github.beingnoability.uvuplayer.ui.recent

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.local.LocalDirectory
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.ui.navigation.MediaBrowserRoute
import kotlinx.coroutines.withTimeoutOrNull

private const val NEXT_EPISODE_QUEUE_TIMEOUT_MS = 4_000L
private val MULTI_SLASH_REGEX = Regex("/+")

internal sealed interface RecentNextEpisodeResult {
    data class Ready(val media: PlayableMedia) : RecentNextEpisodeResult
    data object NoNextEpisode : RecentNextEpisodeResult
    data class Unavailable(val message: String) : RecentNextEpisodeResult
}

internal fun isRecordEligibleForNextEpisode(record: PlaybackRecord): Boolean {
    if (record.source_kind.equals("EXTERNAL", ignoreCase = true)) return false
    return record.is_completed == 1L || record.watch_progress >= 0.90
}

/**
 * 为「继续观看」记录解析「打开所在目录」路由：
 * - `WEBDAV` / `SMB`：从 `media_key` 解析连接 ID 与规范父目录路径；
 * - `LOCAL` / `CONTENT_URI`：与已保存本地目录做最长前缀匹配，未命中返回 `null`（UI 隐藏入口，杜绝死链）；
 * - `EXTERNAL` 或未知协议：恒返回 `null`。
 */
internal fun resolveFolderRouteForRecord(
    record: PlaybackRecord,
    savedLocalDirs: List<LocalDirectory>,
): MediaBrowserRoute? = when (record.source_kind) {
    "WEBDAV" -> resolveRemoteFolderRoute(record.media_key, prefix = "webdav:", providerId = "WEBDAV")
    "SMB" -> resolveRemoteFolderRoute(record.media_key, prefix = "smb:", providerId = "SMB")
    "LOCAL", "CONTENT_URI" -> resolveLocalFolderRoute(record, savedLocalDirs)
    else -> null
}

private fun resolveRemoteFolderRoute(
    mediaKey: String,
    prefix: String,
    providerId: String,
): MediaBrowserRoute? {
    val trimmed = mediaKey.trim()
    if (!trimmed.startsWith(prefix)) return null
    val rest = trimmed.removePrefix(prefix)
    val sep = rest.indexOf(':')
    if (sep <= 0 || sep >= rest.lastIndex) return null
    val connId = rest.substring(0, sep).trim()
    val rawPath = rest.substring(sep + 1)
        .substringBefore('?')
        .substringBefore('#')
        .trim()
    if (connId.isEmpty() || rawPath.isEmpty()) return null
    val parent = normalizeParentSlashPath(rawPath)
    return MediaBrowserRoute.create(
        providerId = providerId,
        itemId = connId,
        initialPath = if (parent == "/") null else "$parent/",
    )
}

private fun resolveLocalFolderRoute(
    record: PlaybackRecord,
    savedLocalDirs: List<LocalDirectory>,
): MediaBrowserRoute? {
    if (savedLocalDirs.isEmpty()) return null
    val rawCandidate = record.content_uri?.takeIf { it.isNotBlank() }
        ?: record.media_key.removePrefix("local:").takeIf { record.media_key.startsWith("local:") && it.isNotBlank() }
        ?: record.url.takeIf { it.isNotBlank() }
        ?: return null
    val clean = rawCandidate.trim().substringBefore('?').substringBefore('#')
    if (clean.startsWith("content://", ignoreCase = true)) {
        return resolveSafLocalFolderRoute(clean, savedLocalDirs)
    }
    val fsPath = normalizeLocalFsPath(clean) ?: return null
    val parentDir = normalizeParentSlashPath(fsPath)
    var bestDir: LocalDirectory? = null
    var bestRootLen = -1
    var bestRootNorm = ""
    for (dir in savedLocalDirs) {
        val rootNorm = normalizeLocalFsPath(dir.uri) ?: continue
        val matches = parentDir == rootNorm ||
            (rootNorm == "/" && parentDir.startsWith("/")) ||
            (rootNorm != "/" && parentDir.startsWith("$rootNorm/"))
        if (matches && rootNorm.length > bestRootLen) {
            bestDir = dir
            bestRootLen = rootNorm.length
            bestRootNorm = rootNorm
        }
    }
    val matched = bestDir ?: return null
    return MediaBrowserRoute.create(
        providerId = "LOCAL",
        itemId = matched.uri,
        initialPath = if (parentDir == bestRootNorm) null else parentDir,
    )
}

private fun resolveSafLocalFolderRoute(
    rawUri: String,
    savedLocalDirs: List<LocalDirectory>,
): MediaBrowserRoute? {
    val treeIdx = rawUri.indexOf("/tree/")
    val docIdx = rawUri.indexOf("/document/")
    if (treeIdx < 0 || docIdx <= treeIdx) return null
    val docId = decodeUrlComponentPreservingPlus(rawUri.substring(docIdx + 10).trim('/')).trim()
    if (docId.isEmpty()) return null
    val parentDocId = parentOfSafDocumentId(docId)
    if (parentDocId.isEmpty()) return null

    var bestDir: LocalDirectory? = null
    var bestTreeId = ""
    for (dir in savedLocalDirs) {
        val dirUri = dir.uri.trim()
        if (!dirUri.startsWith("content://", ignoreCase = true)) continue
        val savedTreeIdx = dirUri.indexOf("/tree/")
        if (savedTreeIdx < 0) continue
        val savedEncodedTree = dirUri.substring(savedTreeIdx + 6)
            .substringBefore("/document/")
            .trim('/')
        val savedTreeId = decodeUrlComponentPreservingPlus(savedEncodedTree).trim()
        if (savedTreeId.isEmpty()) continue
        val matches = parentDocId == savedTreeId ||
            (savedTreeId.endsWith(":") && parentDocId.startsWith(savedTreeId)) ||
            parentDocId.startsWith("$savedTreeId/")
        if (matches && savedTreeId.length > bestTreeId.length) {
            bestDir = dir
            bestTreeId = savedTreeId
        }
    }
    val matched = bestDir ?: return null
    val initialPath = if (parentDocId == bestTreeId) {
        null
    } else {
        val treeBase = matched.uri.trimEnd('/').substringBefore("/document/")
        "$treeBase/document/${percentEncodeSafDocId(parentDocId)}"
    }
    return MediaBrowserRoute.create(
        providerId = "LOCAL",
        itemId = matched.uri,
        initialPath = initialPath,
    )
}

internal fun selectNextEpisodeFromQueue(queue: PlaybackQueue?): PlayableMedia? {
    if (queue == null) return null
    val nextIdx = queue.currentIndex + 1
    if (nextIdx !in queue.items.indices) return null
    val nextQueue = queue.copy(currentIndex = nextIdx)
    return queue.items[nextIdx].copy(playbackQueue = nextQueue)
}

internal suspend fun resolveNextEpisodeForRecentRecord(
    context: Context,
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
): RecentNextEpisodeResult {
    val provider = if (registry != null) {
        registry.find(record.source_kind)
    } else {
        MediaSourceRegistry.find(record.source_kind)
    } ?: return RecentNextEpisodeResult.Unavailable(
        context.localizedStringOrFallback(
            R.string.ui_recent_plugin_missing_error,
            "Source plugin not installed (${record.source_kind}); cannot play this history item",
            record.source_kind,
        ),
    )

    val ready = when (val prepared = prepareRecentRecordLaunch(context, record, registry)) {
        is RecentRecordLaunchResult.Ready -> prepared.media
        is RecentRecordLaunchResult.Unavailable -> return RecentNextEpisodeResult.Unavailable(prepared.message)
    }
    val siblingCtx = SiblingMediaContext(
        mediaKey = ready.mediaKey ?: record.media_key,
        contentUri = ready.contentUri ?: record.content_uri,
        playUrl = ready.url,
        recordUrl = ready.url,
        videoTitle = ready.title,
        fileNameHint = ready.title,
        headers = ready.headers,
        fileSizeBytes = ready.fileSizeBytes,
    )
    val queue = withTimeoutOrNull(NEXT_EPISODE_QUEUE_TIMEOUT_MS) {
        runSuspendCatching {
            provider.buildSiblingQueue(context = context.applicationContext, media = siblingCtx, fallbackMedia = ready)
        }.getOrNull()
    }
    val nextMedia = selectNextEpisodeFromQueue(queue) ?: return RecentNextEpisodeResult.NoNextEpisode
    return RecentNextEpisodeResult.Ready(nextMedia)
}

private fun normalizeLocalFsPath(raw: String): String? {
    val clean = raw.trim().substringBefore('?').substringBefore('#')
    val path = when {
        clean.startsWith("file://", ignoreCase = true) -> decodeUrlComponentPreservingPlus(clean.removePrefix("file://"))
        clean.startsWith("/") -> clean
        else -> return null
    }
    val collapsed = MULTI_SLASH_REGEX.replace(path.replace('\\', '/'), "/")
    return if (collapsed == "/") "/" else collapsed.trimEnd('/')
}

private fun normalizeParentSlashPath(rawPath: String): String {
    val normalized = MULTI_SLASH_REGEX.replace(rawPath.replace('\\', '/'), "/").trimEnd('/')
    val slash = normalized.lastIndexOf('/')
    return if (slash <= 0) "/" else normalized.substring(0, slash)
}

private fun parentOfSafDocumentId(docId: String): String {
    val clean = docId.trimEnd('/')
    val slash = clean.lastIndexOf('/')
    if (slash > 0) return clean.substring(0, slash)
    val colon = clean.lastIndexOf(':')
    if (colon >= 0) return clean.substring(0, colon + 1)
    return ""
}

internal fun percentEncodeSafDocId(value: String): String {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        val isUnreserved = (c in 'A'.code..'Z'.code) ||
            (c in 'a'.code..'z'.code) ||
            (c in '0'.code..'9'.code) ||
            c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
        if (isUnreserved) {
            sb.append(c.toChar())
        } else {
            sb.append('%')
            sb.append(HEX_CHARS[c ushr 4])
            sb.append(HEX_CHARS[c and 0x0F])
        }
    }
    return sb.toString()
}

private val HEX_CHARS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
