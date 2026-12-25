package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceSupport
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * 外部 Intent 拉起与纯内存临时直链的内置提供者（不提供媒体源管理列表 UI）：
 * - 全链路统一默认 `persistHistoryOverride = false`（不污染继续观看与备份，自动触发扩展无痕模式）；
 * - 切集时对每项执行二次安全校验（禁止自家 `FileProvider` `content://`、规范化 `file://` 黑名单）；
 * - 支持外部 HTTP(S) 16 MiB Range 前缀哈希、受父目录约束的 `file://`·SAF/桥接 `content://`、
 *   Ephemeral SMB/WebDAV 与通用 HTTP(S)/本地回环代理同目录字幕、旁挂弹幕及可枚举目录异步选集队列。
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

        // 1. 纯内存临时 SMB 直链会话（主集或严格同 `(host, port, share)` 的会话内队列分集）
        if (session?.ephemeralDirectSource is EphemeralDirectSource.Smb &&
            request.url.startsWith("smb://", ignoreCase = true)
        ) {
            prepareEphemeralSmbTarget(session, request)?.let { return it }
        }

        // 2. 纯内存临时 WebDAV / HTTP-Basic 直链会话（主集或严格同源同目录的会话内队列分集）
        if (session?.ephemeralDirectSource is EphemeralDirectSource.WebDav) {
            prepareEphemeralWebDavTarget(session, request)?.let { return it }
        }

        // 3. 标准外部拉起目标（content://、file:// 或 http(s)://）：每次起播/切集均执行二次安全校验
        val playUrl = request.contentUri ?: request.url
        validateStandardExternalTarget(context, playUrl)

        val isHttp = playUrl.startsWith("http://", ignoreCase = true) ||
            playUrl.startsWith("https://", ignoreCase = true)
        val sanitizedRecordUrl = if (isHttp) ExternalUriSecurityPolicy.stripUrlSecrets(playUrl) else request.url
        val headers = if (isHttp) session?.headersForUrl(playUrl).orEmpty() else emptyMap()
        val redirectPolicy = if (headers.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW

        // 仅主集精确匹配透传外部附带弹幕（严禁按去 query URL 比较，防止 `?id=101` 与 `?id=102` 误串挂）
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

    private fun prepareEphemeralSmbTarget(
        session: ExternalLaunchSession,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget? {
        val resolvedSmb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(
            token = request.launchSessionToken,
            targetUrl = request.url,
        ) ?: return null
        val token = requireNotNull(request.launchSessionToken)
        val attachments = if (session.matchesMainItem(resolvedSmb.sanitizedUrl, null)) {
            session.externalAttachments
        } else {
            emptyList()
        }
        return PreparedPlaybackTarget(
            url = resolvedSmb.sanitizedUrl,
            recordUrl = resolvedSmb.sanitizedUrl,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.DENY,
            contentUri = null,
            mediaKey = ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(token, resolvedSmb.sanitizedUrl),
            providerId = providerId,
            sourceKind = MediaSourceKind.EXTERNAL,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            logicalPath = ExternalUriSecurityPolicy.extractExternalLogicalPath(resolvedSmb.sanitizedUrl),
            byteSessionFactory = SmbMediaSourceProvider.createSmbByteSessionFactory(
                resolvedSmb.connection,
                resolvedSmb.relativePath,
            ),
            externalAttachments = attachments,
            persistHistoryOverride = false,
        )
    }

    private fun prepareEphemeralWebDavTarget(
        session: ExternalLaunchSession,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget? {
        val resolvedDav = ExternalLaunchSessionRegistry.resolveEphemeralWebDavTarget(
            token = request.launchSessionToken,
            targetUrl = request.url,
        ) ?: return null
        val mergedHeaders = LinkedHashMap<String, String>(resolvedDav.headers)
        for ((k, v) in session.headersForUrl(resolvedDav.playbackUrl)) {
            if (mergedHeaders.keys.none { it.equals(k, ignoreCase = true) }) {
                mergedHeaders[k] = v
            }
        }
        val attachments = if (session.matchesMainItem(resolvedDav.playbackUrl, null)) {
            session.externalAttachments
        } else {
            emptyList()
        }
        return PreparedPlaybackTarget(
            url = resolvedDav.playbackUrl,
            recordUrl = resolvedDav.sanitizedUrl,
            headers = mergedHeaders,
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
            contentUri = null,
            mediaKey = request.mediaKey ?: MediaKeys.external(resolvedDav.sanitizedUrl),
            providerId = providerId,
            sourceKind = MediaSourceKind.EXTERNAL,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            logicalPath = ExternalUriSecurityPolicy.extractExternalLogicalPath(resolvedDav.sanitizedUrl),
            allowInsecureTls = resolvedDav.allowInsecureTls,
            externalAttachments = attachments,
            persistHistoryOverride = false,
        )
    }

    private fun validateStandardExternalTarget(context: Context, playUrl: String) {
        if (playUrl.startsWith("content://", ignoreCase = true)) {
            val parsedUri = runCatching { playUrl.toUri() }.getOrNull()
                ?: error("Invalid content URI")
            check(!ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, parsedUri)) {
                "Access to app-private content provider is blocked"
            }
        } else if (LocalMediaSourceSupport.isDirectFileUri(playUrl)) {
            val filePath = if (playUrl.startsWith("file://", ignoreCase = true)) {
                runCatching { URI(playUrl).path }.getOrNull() ?: playUrl.toUri().path
            } else {
                playUrl
            }
            checkNotNull(ExternalUriSecurityPolicy.validateLocalFilePath(context, filePath)) {
                "Access to restricted local path is blocked"
            }
        }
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
                request = HttpRangeStreamRequest(
                    url = raw,
                    headers = media.headers,
                    hintSize = media.fileSizeBytes,
                    offset = offset,
                    maxBytes = maxBytes,
                    redirectPolicy = if (media.headers.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW,
                ),
                onChunk = onChunk,
            )
        }
        if (raw.startsWith("smb://", ignoreCase = true)) {
            val (token, expectedUrl) = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
                ?: return null
            val smb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(token, expectedUrl) ?: return null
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
                val uri = runCatching { raw.toUri() }.getOrNull() ?: return null
                if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return null
            } else if (LocalMediaSourceSupport.isDirectFileUri(raw)) {
                val path = if (raw.startsWith("file://", ignoreCase = true)) {
                    runCatching { URI(raw).path }.getOrNull() ?: raw.toUri().path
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
    ): SidecarFile? = loadSiblingSidecar(
        context = context,
        media = SiblingMediaContext(
            mediaKey = media.mediaKey,
            contentUri = media.contentUri,
            playUrl = media.url,
            recordUrl = media.url,
            videoTitle = media.title,
            fileNameHint = SiblingFileNameResolver.resolveSiblingFileName(
                playUrl = media.url,
                contentUri = media.contentUri,
                fallbackTitle = media.title,
                contentResolver = context?.contentResolver,
            ),
            headers = media.headers,
            fileSizeBytes = media.fileSizeBytes,
        ),
        suffixes = suffixes,
        maxBytes = maxBytes,
    )

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: SiblingMediaContext,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? {
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(parsedSmbKey.first, parsedSmbKey.second)
                ?: return null
            return SmbMediaSourceProvider.loadSmbConnectionSiblingSidecar(
                conn = smb.connection,
                relativePath = smb.relativePath,
                suffixes = suffixes,
                maxBytes = maxBytes,
            )
        }
        val raw = resolveExternalSiblingTarget(media) ?: return null
        if (LocalMediaSourceSupport.isDirectFileUri(raw) || raw.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.loadSiblingSidecar(
                context = context,
                target = raw,
                videoTitle = media.fileNameHint.ifBlank { media.videoTitle },
                suffixes = suffixes,
                maxBytes = maxBytes,
                enforceExternalFilePolicy = true,
            )
        }
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            val httpCtx = resolveSessionHttpContext(media, raw)
            return HttpSiblingResourceDiscovery.loadSiblingSidecar(
                request = HttpSiblingProbeRequest(
                    playUrl = raw,
                    headers = httpCtx.headers,
                    allowInsecureTls = httpCtx.allowInsecureTls,
                    isEphemeralWebDav = httpCtx.isEphemeralWebDav,
                    videoSizeBytes = media.fileSizeBytes,
                    cache = httpCtx.cache,
                ),
                suffixes = suffixes,
                maxBytes = maxBytes,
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
    ): List<SiblingSubtitleCandidate> = listSiblingSubtitles(
        context = context,
        media = SiblingMediaContext(
            mediaKey = mediaKey,
            contentUri = contentUri,
            videoTitle = videoTitle,
            fileNameHint = SiblingFileNameResolver.resolveSiblingFileName(
                playUrl = resolveLegacyUrlFromMediaKey(mediaKey),
                contentUri = contentUri,
                fallbackTitle = videoTitle,
                contentResolver = context?.contentResolver,
            ),
        ),
        preference = preference,
    )

    override suspend fun listSiblingSubtitles(
        context: Context?,
        media: SiblingMediaContext,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val effectiveTitle = media.fileNameHint.ifBlank {
            SiblingFileNameResolver.resolveSiblingFileName(
                playUrl = media.playUrl.ifBlank { media.recordUrl },
                contentUri = media.contentUri,
                fallbackTitle = media.videoTitle,
                contentResolver = context?.contentResolver,
            )
        }
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(parsedSmbKey.first, parsedSmbKey.second)
                ?: return emptyList()
            return SmbMediaSourceProvider.listSmbConnectionSiblingSubtitles(
                conn = smb.connection,
                relativePath = smb.relativePath,
                videoTitle = effectiveTitle,
                preference = preference,
            )
        }
        val target = resolveExternalSiblingTarget(media) ?: return emptyList()
        if (LocalMediaSourceSupport.isDirectFileUri(target) || target.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.listSiblingSubtitles(
                context = context,
                contentUri = target,
                videoTitle = effectiveTitle,
                preference = preference,
                enforceExternalFilePolicy = true,
            )
        }
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val httpCtx = resolveSessionHttpContext(media, target)
            return HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = target,
                headers = httpCtx.headers,
                allowInsecureTls = httpCtx.allowInsecureTls,
                preference = preference,
                isEphemeralWebDav = httpCtx.isEphemeralWebDav,
                videoSizeBytes = media.fileSizeBytes,
                cache = httpCtx.cache,
            )
        }
        return emptyList()
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> = listAllSiblingSubtitles(
        context = context,
        media = SiblingMediaContext(
            mediaKey = mediaKey,
            contentUri = contentUri,
            fileNameHint = SiblingFileNameResolver.resolveSiblingFileName(
                playUrl = resolveLegacyUrlFromMediaKey(mediaKey),
                contentUri = contentUri,
                fallbackTitle = "",
                contentResolver = context?.contentResolver,
            ),
        ),
    )

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        media: SiblingMediaContext,
    ): List<SiblingSubtitleCandidate> {
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
        if (parsedSmbKey != null) {
            val smb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(parsedSmbKey.first, parsedSmbKey.second)
                ?: return emptyList()
            return SmbMediaSourceProvider.listAllSmbConnectionSiblingSubtitles(
                conn = smb.connection,
                relativePath = smb.relativePath,
            )
        }
        val target = resolveExternalSiblingTarget(media) ?: return emptyList()
        if (LocalMediaSourceSupport.isDirectFileUri(target) || target.startsWith("content://", ignoreCase = true)) {
            return LocalMediaSourceSupport.listAllSiblingSubtitles(
                context = context,
                contentUri = target,
                enforceExternalFilePolicy = true,
            )
        }
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val httpCtx = resolveSessionHttpContext(media, target)
            return HttpSiblingResourceDiscovery.listAllSiblingSubtitles(
                playUrl = target,
                headers = httpCtx.headers,
                allowInsecureTls = httpCtx.allowInsecureTls,
                isEphemeralWebDav = httpCtx.isEphemeralWebDav,
                videoSizeBytes = media.fileSizeBytes,
                cache = httpCtx.cache,
            )
        }
        return emptyList()
    }

    /**
     * 外部单集异步同目录选集队列补全：
     * 严格仅限真实可枚举目录（安全本地 `file://`、三因子验证桥接 SAF Tree、Ephemeral SMB、Layer 1 目录枚举成功的 HTTP/WebDAV），
     * 严禁对不可列目录的 HTTP 服务器猜文件名拼队列。
     */
    override suspend fun buildSiblingQueue(
        context: Context,
        media: SiblingMediaContext,
        fallbackMedia: PlayableMedia,
    ): PlaybackQueue? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        settingsRepo.awaitLoaded()
        val sortPreset = settingsRepo.state.value.browser.sortPreset

        // 1. Ephemeral SMB 同共享同目录枚举
        val parsedSmbKey = ExternalLaunchSessionRegistry.parseEphemeralSmbMediaKey(media.mediaKey)
        if (parsedSmbKey != null) {
            val (token, expectedUrl) = parsedSmbKey
            val smb = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(token, expectedUrl) ?: return@withContext null
            val mainParsed = DirectNetworkUriParser.parse(smb.sanitizedUrl) as? ParsedDirectNetworkUri.Smb
                ?: return@withContext null
            val videos = SmbMediaSourceProvider.listSmbConnectionSiblingVideos(smb.connection, smb.relativePath)
            if (videos.size <= 1) return@withContext null
            val sorted = WebDavFileSorter.sortInBackground(videos, sortPreset)
            val currentRel = smb.relativePath.replace('\\', '/').trim('/')
            val currentIdx = sorted.indexOfFirst { entry ->
                entry.path.replace('\\', '/').trim('/').equals(currentRel, ignoreCase = true)
            }.takeIf { it >= 0 } ?: return@withContext null
            val items = sorted.map { entry ->
                val rel = entry.path.replace('\\', '/').trim('/')
                val normalized = DirectNetworkUriParser.buildSanitizedSmbUrl(
                    host = mainParsed.host,
                    port = mainParsed.port,
                    share = mainParsed.share,
                    relativePath = rel,
                )
                PlayableMedia(
                    url = normalized,
                    title = entry.name,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = PROVIDER_ID,
                    contentUri = null,
                    mediaKey = ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(token, normalized),
                    fileSizeBytes = entry.size.takeIf { it > 0L },
                )
            }
            return@withContext items[currentIdx].withPlaybackQueue(items, currentIdx).playbackQueue
        }

        val target = resolveExternalSiblingTarget(media) ?: return@withContext null

        // 2. 本地 file:// 或三因子验证桥接 SAF Tree
        if (LocalMediaSourceSupport.isDirectFileUri(target) || target.startsWith("content://", ignoreCase = true)) {
            val resolved = LocalMediaSourceSupport.resolveSiblingVideosForQueue(
                context = appContext,
                target = target,
                enforceExternalFilePolicy = true,
            ) ?: return@withContext null
            val (rawEntries, isDirect, matchedTarget) = resolved
            val sorted = WebDavFileSorter.sortInBackground(rawEntries, sortPreset)
            val currentIdx = sorted.indexOfFirst { entry -> entry.path == matchedTarget }
                .takeIf { it >= 0 }
                ?: sorted.indexOfFirst { entry ->
                    entry.name.equals(media.fileNameHint.ifBlank { media.videoTitle }, ignoreCase = true)
                }.takeIf { it >= 0 }
                ?: return@withContext null
            val items = sorted.map { entry ->
                PlayableMedia(
                    url = entry.path,
                    title = entry.name,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = PROVIDER_ID,
                    contentUri = if (isDirect) null else entry.path,
                    mediaKey = MediaKeys.external(entry.path),
                    fileSizeBytes = entry.size.takeIf { it > 0L },
                )
            }
            return@withContext items[currentIdx].withPlaybackQueue(items, currentIdx).playbackQueue
        }

        // 3. HTTP(S) / Ephemeral WebDAV（严格仅限 Layer 1 目录枚举成功时）
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val httpCtx = resolveSessionHttpContext(media, target)
            val videos = HttpSiblingResourceDiscovery.listDirectoryVideosIfEnumerable(
                playUrl = target,
                headers = httpCtx.headers,
                allowInsecureTls = httpCtx.allowInsecureTls,
                isEphemeralWebDav = httpCtx.isEphemeralWebDav,
                cache = httpCtx.cache,
            )
            if (videos.size <= 1) return@withContext null
            val sorted = WebDavFileSorter.sortInBackground(videos, sortPreset)
            val targetName = SiblingFileNameResolver.extractFileNameFromUrlOrPath(target).orEmpty()
            val cleanTarget = ExternalUriSecurityPolicy.stripUrlSecrets(target)
            val currentIdx = sorted.indexOfFirst { entry ->
                ExternalUriSecurityPolicy.stripUrlSecrets(entry.path) == cleanTarget ||
                    (targetName.isNotEmpty() && entry.name.equals(targetName, ignoreCase = true))
            }.takeIf { it >= 0 } ?: return@withContext null
            val items = sorted.map { entry ->
                val cleanUrl = ExternalUriSecurityPolicy.stripUrlSecrets(entry.path)
                PlayableMedia(
                    url = entry.path,
                    title = entry.name,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = PROVIDER_ID,
                    contentUri = null,
                    mediaKey = MediaKeys.external(cleanUrl),
                    fileSizeBytes = entry.size.takeIf { it > 0L },
                )
            }
            return@withContext items[currentIdx].withPlaybackQueue(items, currentIdx).playbackQueue
        }
        null
    }

    private data class ResolvedHttpSessionContext(
        val headers: Map<String, String>,
        val allowInsecureTls: Boolean,
        val isEphemeralWebDav: Boolean,
        val cache: SiblingDiscoveryCache?,
    )

    private fun resolveSessionHttpContext(media: SiblingMediaContext, targetUrl: String): ResolvedHttpSessionContext {
        val session = ExternalLaunchSessionRegistry.get(media.launchSessionToken)
        // 严格按同源且同父目录边界校验 Ephemeral WebDAV：严禁向异目录或异源主机泄漏 dav.headers / allowInsecureTls / WebDAV 探测放行
        val resolvedDav = ExternalLaunchSessionRegistry.resolveEphemeralWebDavTarget(
            token = media.launchSessionToken,
            targetUrl = targetUrl,
        )
        val mergedHeaders = LinkedHashMap<String, String>()
        if (resolvedDav != null) {
            mergedHeaders.putAll(resolvedDav.headers)
        }
        session?.headersForUrl(targetUrl)?.forEach { (k, v) ->
            if (mergedHeaders.keys.none { it.equals(k, ignoreCase = true) }) {
                mergedHeaders[k] = v
            }
        }
        if (mergedHeaders.isEmpty() && media.headers.isNotEmpty()) {
            mergedHeaders.putAll(media.headers)
        }
        val allowInsecure = media.allowInsecureTls || (resolvedDav?.allowInsecureTls == true)
        return ResolvedHttpSessionContext(
            headers = mergedHeaders,
            allowInsecureTls = allowInsecure,
            isEphemeralWebDav = resolvedDav != null,
            cache = session?.siblingDiscoveryCache,
        )
    }

    private fun resolveExternalSiblingTarget(media: SiblingMediaContext): String? {
        if (!media.contentUri.isNullOrBlank()) return media.contentUri
        if (media.playUrl.isNotBlank()) return media.playUrl
        if (media.recordUrl.isNotBlank()) return media.recordUrl
        return resolveLegacyUrlFromMediaKey(media.mediaKey)
    }

    private fun resolveLegacyUrlFromMediaKey(mediaKey: String?): String? {
        val raw = mediaKey?.removePrefix("ext:")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return raw.substringBefore('#')
    }

    companion object {
        const val PROVIDER_ID = "EXTERNAL"
    }
}
