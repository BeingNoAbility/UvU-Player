package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import android.net.Uri
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceSupport
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import java.net.URI

/**
 * 外部 Intent 拉起与纯内存临时直链的内置提供者（不提供媒体源管理列表 UI）：
 * - 全链路统一默认 `persistHistoryOverride = false`（不污染继续观看与备份，自动触发扩展无痕模式）；
 * - 切集时对每项执行二次安全校验（禁止自家 `FileProvider` `content://`、规范化 `file://` 黑名单）；
 * - 支持外部 HTTP(S) 16 MiB Range 前缀哈希、受父目录约束的 `file://`·SAF `content://` 及 Ephemeral SMB 同目录字幕与旁挂弹幕。
 */
class ExternalMediaSourceProvider : MediaSourceProvider {
    override val providerId: String = PROVIDER_ID
    override val displayName: String = "External"

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.player_source_external, displayName)

    override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        ExtensionSourceKind.EXTERNAL_INTENT

    override fun resolveLogicalPath(target: PreparedPlaybackTarget): String =
        target.logicalPath.ifBlank {
            ExternalUriSecurityPolicy.extractExternalLogicalPath(target.recordUrl.ifBlank { target.url })
        }

    override fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String): String? {
        val identity = target.recordUrl.ifBlank { target.url }
        if (!identity.startsWith("http://", ignoreCase = true) && !identity.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return ExternalUriSecurityPolicy.stripUrlSecrets(identity)
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val session = ExternalLaunchSessionRegistry.get(request.launchSessionToken)
        val ephemeral = session?.ephemeralDirectSource
        val requestCleanUrl = ExternalUriSecurityPolicy.stripUrlSecrets(request.url)

        // 1. 纯内存临时 SMB 直链会话（且当前请求匹配该会话目标；mediaKey 绑定 launchSessionToken 彻底隔离会话）
        if (ephemeral is EphemeralDirectSource.Smb && requestCleanUrl == ephemeral.sanitizedUrl) {
            val token = requireNotNull(request.launchSessionToken)
            return PreparedPlaybackTarget(
                url = ephemeral.sanitizedUrl,
                recordUrl = ephemeral.sanitizedUrl,
                headers = emptyMap(),
                httpRedirectPolicy = HttpRedirectPolicy.DENY,
                contentUri = null,
                mediaKey = ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(token, ephemeral.sanitizedUrl),
                providerId = providerId,
                sourceKind = MediaSourceKind.EXTERNAL,
                fileSizeBytes = request.fileSizeBytes,
                metadataBag = request.metadataBag,
                logicalPath = ExternalUriSecurityPolicy.extractExternalLogicalPath(ephemeral.sanitizedUrl),
                byteSessionFactory = SmbMediaSourceProvider.createSmbByteSessionFactory(
                    ephemeral.connection,
                    ephemeral.relativePath,
                ),
                externalAttachments = session.externalAttachments,
                persistHistoryOverride = false,
            )
        }

        // 2. 纯内存临时 WebDAV / HTTP-Basic 直链会话（且当前请求匹配该会话目标）
        if (ephemeral is EphemeralDirectSource.WebDav && requestCleanUrl == ephemeral.sanitizedUrl) {
            val mergedHeaders = LinkedHashMap<String, String>(ephemeral.headers)
            for ((k, v) in session.headersForUrl(ephemeral.playbackUrl)) {
                if (mergedHeaders.keys.none { it.equals(k, ignoreCase = true) }) {
                    mergedHeaders[k] = v
                }
            }
            return PreparedPlaybackTarget(
                url = ephemeral.playbackUrl,
                recordUrl = ephemeral.sanitizedUrl,
                headers = mergedHeaders,
                httpRedirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
                contentUri = null,
                mediaKey = request.mediaKey ?: MediaKeys.external(ephemeral.sanitizedUrl),
                providerId = providerId,
                sourceKind = MediaSourceKind.EXTERNAL,
                fileSizeBytes = request.fileSizeBytes,
                metadataBag = request.metadataBag,
                logicalPath = ExternalUriSecurityPolicy.extractExternalLogicalPath(ephemeral.sanitizedUrl),
                allowInsecureTls = ephemeral.allowInsecureTls,
                externalAttachments = session.externalAttachments,
                persistHistoryOverride = false,
            )
        }

        // 3. 标准外部拉起目标（content://、file:// 或 http(s)://）：每次起播/切集均执行二次安全校验
        val playUrl = request.contentUri ?: request.url
        if (playUrl.startsWith("content://", ignoreCase = true)) {
            val parsedUri = runCatching { Uri.parse(playUrl) }.getOrNull()
                ?: error("Invalid content URI")
            check(!ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, parsedUri)) {
                "Access to app-private content provider is blocked"
            }
        } else if (LocalMediaSourceSupport.isDirectFileUri(playUrl)) {
            val filePath = if (playUrl.startsWith("file://", ignoreCase = true)) {
                runCatching { URI(playUrl).path }.getOrNull() ?: Uri.parse(playUrl).path
            } else {
                playUrl
            }
            checkNotNull(ExternalUriSecurityPolicy.validateLocalFilePath(context, filePath)) {
                "Access to restricted local path is blocked"
            }
        }

        val isHttp = playUrl.startsWith("http://", ignoreCase = true) ||
            playUrl.startsWith("https://", ignoreCase = true)
        val sanitizedRecordUrl = if (isHttp) ExternalUriSecurityPolicy.stripUrlSecrets(playUrl) else request.url
        val headers = if (isHttp) session?.headersForUrl(playUrl).orEmpty() else emptyMap()
        val redirectPolicy = if (headers.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW

        // 仅主集精确匹配透传外部附带弹幕（严禁按去 query URL 比较，防止 ?id=101 与 ?id=102 误串挂）
        val attachments = if (session != null && session.matchesMainItem(playUrl, request.contentUri)) {
            session.externalAttachments
        } else {
            emptyList()
        }

        return PreparedPlaybackTarget(
            url = playUrl,
            recordUrl = sanitizedRecordUrl,
            headers = headers,
            httpRedirectPolicy = redirectPolicy,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey ?: MediaKeys.external(request.contentUri ?: sanitizedRecordUrl),
            providerId = providerId,
            sourceKind = MediaSourceKind.EXTERNAL,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            logicalPath = ExternalUriSecurityPolicy.extractExternalLogicalPath(sanitizedRecordUrl),
            externalAttachments = attachments,
            persistHistoryOverride = false,
        )
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? {
        val raw = media.contentUri ?: media.url
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return HttpRangeMediaWindowStreamer.stream(
                url = raw,
                headers = media.headers,
                hintSize = media.fileSizeBytes,
                offset = offset,
                maxBytes = maxBytes,
                redirectPolicy = if (media.headers.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW,
                onChunk = onChunk,
            )
        }
        if (raw.startsWith("smb://", ignoreCase = true)) {
            val (token, expectedUrl) = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
                ?: return null
            val smb = ExternalLaunchSessionRegistry.getEphemeralSmb(token, expectedUrl) ?: return null
            return SmbMediaSourceProvider.streamSmbConnectionWindow(
                conn = smb.connection,
                relativePath = smb.relativePath,
                offset = offset,
                maxBytes = maxBytes,
                onChunk = onChunk,
            )
        }
        if (context != null) {
            if (raw.startsWith("content://", ignoreCase = true)) {
                val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
                if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return null
            } else if (LocalMediaSourceSupport.isDirectFileUri(raw)) {
                val path = if (raw.startsWith("file://", ignoreCase = true)) {
                    runCatching { URI(raw).path }.getOrNull() ?: Uri.parse(raw).path
                } else {
                    raw
                }
                if (ExternalUriSecurityPolicy.validateLocalFilePath(context, path) == null) return null
            }
        }
        return LocalMediaSourceSupport.streamMediaWindow(
            context = context,
            rawUriOrPath = raw,
            hintSize = media.fileSizeBytes,
            offset = offset,
            maxBytes = maxBytes,
            onChunk = onChunk,
        )
    }

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? {
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.getEphemeralSmb(parsedSmbKey.first, parsedSmbKey.second)
                ?: return null
            return SmbMediaSourceProvider.loadSmbConnectionSiblingSidecar(
                conn = smb.connection,
                relativePath = smb.relativePath,
                suffixes = suffixes,
                maxBytes = maxBytes,
            )
        }
        val raw = media.contentUri ?: media.url.ifBlank { media.mediaKey?.removePrefix("ext:").orEmpty() }
        if (raw.isBlank()) return null
        if (LocalMediaSourceSupport.isDirectFileUri(raw) || raw.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.loadSiblingSidecar(
                context = context,
                target = raw,
                videoTitle = media.title,
                suffixes = suffixes,
                maxBytes = maxBytes,
                enforceExternalFilePolicy = true,
            )
        }
        return null
    }

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.getEphemeralSmb(parsedSmbKey.first, parsedSmbKey.second)
                ?: return emptyList()
            return SmbMediaSourceProvider.listSmbConnectionSiblingSubtitles(
                conn = smb.connection,
                relativePath = smb.relativePath,
                videoTitle = videoTitle,
                preference = preference,
            )
        }
        val target = resolveExternalSiblingTarget(mediaKey, contentUri) ?: return emptyList()
        if (LocalMediaSourceSupport.isDirectFileUri(target) || target.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.listSiblingSubtitles(
                context = context,
                contentUri = target,
                videoTitle = videoTitle,
                preference = preference,
                enforceExternalFilePolicy = true,
            )
        }
        return emptyList()
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.getEphemeralSmb(parsedSmbKey.first, parsedSmbKey.second)
                ?: return emptyList()
            return SmbMediaSourceProvider.listAllSmbConnectionSiblingSubtitles(
                conn = smb.connection,
                relativePath = smb.relativePath,
            )
        }
        val target = resolveExternalSiblingTarget(mediaKey, contentUri) ?: return emptyList()
        if (LocalMediaSourceSupport.isDirectFileUri(target) || target.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.listAllSiblingSubtitles(
                context = context,
                contentUri = target,
                enforceExternalFilePolicy = true,
            )
        }
        return emptyList()
    }

    private fun resolveExternalSiblingTarget(mediaKey: String?, contentUri: String?): String? {
        if (!contentUri.isNullOrBlank()) return contentUri
        val raw = mediaKey?.removePrefix("ext:")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return raw
    }

    companion object {
        const val PROVIDER_ID = "EXTERNAL"
    }
}
