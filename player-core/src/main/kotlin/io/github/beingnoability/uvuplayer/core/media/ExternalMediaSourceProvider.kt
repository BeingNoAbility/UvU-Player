package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceSupport

/**
 * 外部 Intent 拉起及传统 EXTERNAL 记录的内置提供者（不提供媒体源管理列表 UI）。
 */
class ExternalMediaSourceProvider : MediaSourceProvider {
    override val providerId: String = PROVIDER_ID
    override val displayName: String = "External"

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.player_source_external, displayName)

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val playUrl = request.contentUri ?: request.url
        return PreparedPlaybackTarget(
            url = playUrl,
            recordUrl = request.url,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = providerId,
            sourceKind = MediaSourceKind.EXTERNAL,
            fileSizeBytes = request.fileSizeBytes,
        )
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = LocalMediaSourceSupport.streamMediaWindow(
        context = context,
        rawUriOrPath = media.contentUri ?: media.url,
        hintSize = media.fileSizeBytes,
        offset = offset,
        maxBytes = maxBytes,
        onChunk = onChunk,
    )

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val target = contentUri ?: return emptyList()
        return LocalMediaSourceSupport.listSiblingSubtitles(context, target, videoTitle, preference)
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val target = contentUri ?: return emptyList()
        return LocalMediaSourceSupport.listAllSiblingSubtitles(context, target)
    }

    companion object {
        const val PROVIDER_ID = "EXTERNAL"
    }
}
