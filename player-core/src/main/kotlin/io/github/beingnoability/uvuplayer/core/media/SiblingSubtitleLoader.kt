package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 同目录外挂字幕加载器：
 * 通过 [MediaSourceRegistry] 委托给激活的 [MediaSourceProvider]（WebDAV / SMB / 本地 / 第三方来源）
 * 列出并流式下载同目录字幕，避免对单一协议硬编码。
 */
class SiblingSubtitleLoader(
    private val context: Context?,
    private val registry: MediaSourceRegistryStore? = null,
) {
    typealias Candidate = SiblingSubtitleCandidate

    suspend fun listCandidates(
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String = "sc",
        providerId: String? = null,
    ): List<Candidate> = withContext(Dispatchers.IO) {
        val baseName = videoTitle.substringBeforeLast('.').trim()
        if (baseName.isEmpty()) return@withContext emptyList()
        val provider = resolveProvider(mediaKey, contentUri, providerId) ?: return@withContext emptyList()
        provider.listSiblingSubtitles(context, mediaKey, contentUri, videoTitle, preference)
    }

    /** 使用完整 [SiblingMediaContext] 列同目录自动字幕候选（透传 `fileNameHint`/`playUrl`/`headers`/`launchSessionToken`）。 */
    suspend fun listCandidates(
        media: SiblingMediaContext,
        preference: String = "sc",
        providerId: String? = null,
    ): List<Candidate> = withContext(Dispatchers.IO) {
        val effectiveName = media.fileNameHint.ifBlank { media.videoTitle }
        val baseName = effectiveName.substringBeforeLast('.').trim()
        if (baseName.isEmpty()) return@withContext emptyList()
        val provider = resolveProvider(media.mediaKey, media.contentUri, providerId) ?: return@withContext emptyList()
        provider.listSiblingSubtitles(context, media, preference)
    }

    /** 下载到调用方拥有的会话临时文件；失败删除部分文件并返回 null。 */
    suspend fun download(candidate: Candidate, destination: File): File? = withContext(Dispatchers.IO) {
        var completed = false
        try {
            val parent = destination.parentFile
            check(parent == null || parent.isDirectory || parent.mkdirs()) { "Failed to create subtitle temp directory" }
            if (candidate.fetch(destination)) {
                completed = true
                destination
            } else {
                null
            }
        } finally {
            if (!completed) runCatching { destination.delete() }
        }
    }

    /** 列同目录所有字幕文件(不限同名), 按文件名排序。用于手动选择器。 */
    suspend fun listAllSubtitles(
        mediaKey: String?,
        contentUri: String?,
        providerId: String? = null,
    ): List<Candidate> = withContext(Dispatchers.IO) {
        val provider = resolveProvider(mediaKey, contentUri, providerId) ?: return@withContext emptyList()
        provider.listAllSiblingSubtitles(context, mediaKey, contentUri)
    }

    /** 使用完整 [SiblingMediaContext] 列同目录全部字幕文件（供手动「从同目录选择字幕」弹窗）。 */
    suspend fun listAllSubtitles(
        media: SiblingMediaContext,
        providerId: String? = null,
    ): List<Candidate> = withContext(Dispatchers.IO) {
        val provider = resolveProvider(media.mediaKey, media.contentUri, providerId) ?: return@withContext emptyList()
        provider.listAllSiblingSubtitles(context, media)
    }

    private fun resolveProvider(
        mediaKey: String?,
        contentUri: String?,
        providerId: String?,
    ): MediaSourceProvider? = if (registry != null) {
        registry.findByMediaLocator(mediaKey, contentUri, providerId)
    } else {
        MediaSourceRegistry.findByMediaLocator(mediaKey, contentUri, providerId)
    }
}
