package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.OpenableColumns
import io.github.beingnoability.uvuplayer.core.media.DirectNetworkUriParser
import io.github.beingnoability.uvuplayer.core.media.EphemeralDirectSource
import io.github.beingnoability.uvuplayer.core.media.ExternalHeaderSanitizer
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialAudio
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialSubtitle
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.ParsedDirectNetworkUri
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.withPlaybackQueue
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.extension.ExternalIdKeys
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackLocator
import io.github.beingnoability.uvuplayer.ui.player.PlayerLaunchRequest
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID

private const val MAX_EXTERNAL_DANMAKU_STAGE_BYTES = 16L * 1024L * 1024L
private const val MAX_EXTERNAL_VIDEO_LIST_ITEMS = 500
private const val MAX_EXTERNAL_SUB_ITEMS = 16
private const val MAX_EXTERNAL_AUDIO_ITEMS = 8
private const val MAX_EXTERNAL_DANMAKU_ITEMS = 3
private const val MAX_CLIPDATA_SCAN_ITEMS = 500
private const val MAX_METADATA_STRING_LEN = 160
private const val MAX_EXTERNAL_ID_LEN = 64
private const val MAX_START_POSITION_MS = 48L * 60L * 60L * 1000L

internal data class PendingSavedSourceConfirmation(
    val connectionName: String,
    val sanitizedTargetPath: String,
    val sourceKindLabel: String,
    val returnResult: Boolean,
    val sanitizedOriginalUri: String,
    val onConfirm: () -> ExternalParsedLaunchReady,
)

internal data class ExternalParsedLaunchReady(
    val request: PlayerLaunchRequest,
    val launchSessionToken: String,
    val returnResult: Boolean,
    val sanitizedOriginalUri: String,
)

internal sealed interface ExternalIntentParseOutcome {
    data class Ready(val launch: ExternalParsedLaunchReady) : ExternalIntentParseOutcome
    data class NeedsSavedSourceConfirmation(val pending: PendingSavedSourceConfirmation) : ExternalIntentParseOutcome
    data class Rejected(val reasonResId: Int, val fallbackMessage: String) : ExternalIntentParseOutcome
}

/**
 * 外部调用方 Intent 全协议解析器（应用中立，兼容 MX Player / VLC / Android 标准 `ClipData` / 文件管理器 / 网盘 / 媒体库客户端）：
 * - 全段包 `runCatching` 免疫恶意 `BadParcelableException`；
 * - 严格套用 `ExternalUriSecurityPolicy`（禁自家 `FileProvider` `content://`、规范化 `file://` 黑名单）与 `ExternalHeaderSanitizer`；
 * - 所有外部敏感数据仅驻 `ExternalLaunchSessionRegistry` 内存态，默认 `persistHistoryOverride = false`；
 * - 命中已保存 SMB / WebDAV 连接且无内嵌凭据时，强制返回 `NeedsSavedSourceConfirmation` 交由防点击劫持弹窗确认（严格限单目标，禁 `video_list` 提权）。
 */
internal object ExternalPlaybackIntentParser {

    suspend fun parse(
        context: Context,
        intent: Intent?,
        savedSmbConnections: List<SmbConnection>? = null,
        savedWebDavConnections: List<WebDavConnection>? = null,
    ): ExternalIntentParseOutcome {
        if (intent == null) {
            return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")
        }
        return runCatching {
            parseUnsafe(context, intent, savedSmbConnections, savedWebDavConnections)
        }.getOrElse {
            ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")
        }
    }

    private suspend fun parseUnsafe(
        context: Context,
        intent: Intent,
        savedSmbConnections: List<SmbConnection>?,
        savedWebDavConnections: List<WebDavConnection>?,
    ): ExternalIntentParseOutcome {
        val rawUri = extractMainUri(context, intent)
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")

        val scheme = rawUri.scheme?.lowercase()
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")

        val extras = runCatching { intent.extras }.getOrNull()
        val returnResult = readBooleanExtra(extras, "return_result")
        val explicitStartPositionMs = parseExplicitStartPositionMs(extras)
        val sanitizedHeaders = parseCallerHeaders(extras)
        val metadataBag = parseExternalMetadataBag(extras)

        val privatePrefixes = ExternalUriSecurityPolicy.collectPrivateDirPrefixes(context)
        val packageName = context.packageName
        val clipBuckets = collectClipAndMultiShareResources(context, intent, rawUri)

        // 1. 解析并校验主播放目标
        when (scheme) {
            "content" -> {
                if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, rawUri)) {
                    return ExternalIntentParseOutcome.Rejected(R.string.ext_err_blocked_uri, "Access to this URI is not allowed")
                }
                val rawStr = rawUri.toString()
                val title = resolveTitle(extras, context, rawUri, fallbackName = rawUri.lastPathSegment.orEmpty())
                val stagingDir = createStagingDir(context)
                return buildDirectExternalOutcome(
                    context = context,
                    extras = extras,
                    clipBuckets = clipBuckets,
                    privatePrefixes = privatePrefixes,
                    packageName = packageName,
                    stagingDir = stagingDir,
                    playUrl = rawStr,
                    sanitizedOriginUrl = rawStr,
                    contentUri = rawStr,
                    title = title,
                    headers = emptyMap(),
                    ephemeralDirect = null,
                    explicitStartPositionMs = explicitStartPositionMs,
                    returnResult = returnResult,
                    metadataBag = metadataBag,
                )
            }
            "file" -> {
                val canonicalFile = ExternalUriSecurityPolicy.validateLocalFilePath(
                    rawPath = rawUri.path,
                    packageName = packageName,
                    privateDirPrefixes = privatePrefixes,
                ) ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_blocked_uri, "Access to this file path is not allowed")
                val canonicalPath = canonicalFile.path
                val title = resolveTitle(extras, context, rawUri, fallbackName = canonicalFile.name)
                val stagingDir = createStagingDir(context)
                return buildDirectExternalOutcome(
                    context = context,
                    extras = extras,
                    clipBuckets = clipBuckets,
                    privatePrefixes = privatePrefixes,
                    packageName = packageName,
                    stagingDir = stagingDir,
                    playUrl = canonicalPath,
                    sanitizedOriginUrl = canonicalPath,
                    contentUri = null,
                    title = title,
                    headers = emptyMap(),
                    ephemeralDirect = null,
                    explicitStartPositionMs = explicitStartPositionMs,
                    returnResult = returnResult,
                    metadataBag = metadataBag,
                )
            }
            "smb" -> {
                val parsed = DirectNetworkUriParser.parse(rawUri.toString()) as? ParsedDirectNetworkUri.Smb
                    ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Invalid SMB playback link")
                val title = resolveTitle(extras, context, rawUri, fallbackName = parsed.fileName)
                val smbList = savedSmbConnections ?: runCatching {
                    SmbConnectionRepositoryProvider.get(context.applicationContext).loadAll()
                }.getOrDefault(emptyList())
                val matchedSaved = DirectNetworkUriParser.matchSavedSmbConnection(parsed, smbList)
                if (matchedSaved != null) {
                    // 已保存源确认严格限单目标，绝不解析外部 video_list 静默提权访问同服务器其他路径
                    return ExternalIntentParseOutcome.NeedsSavedSourceConfirmation(
                        pending = PendingSavedSourceConfirmation(
                            connectionName = matchedSaved.name,
                            sanitizedTargetPath = "/${parsed.share}/${parsed.relativePath}",
                            sourceKindLabel = "SMB",
                            returnResult = returnResult,
                            sanitizedOriginalUri = parsed.sanitizedUrl,
                            onConfirm = {
                                val stagingDir = createStagingDir(context)
                                val parsedAux = parseAuxiliaryResources(
                                    context = context,
                                    extras = extras,
                                    clipBuckets = clipBuckets,
                                    privatePrefixes = privatePrefixes,
                                    packageName = packageName,
                                    stagingDir = stagingDir,
                                )
                                val locatorUrl = SmbPlaybackLocator(matchedSaved.id, parsed.relativePath).toUrl()
                                val token = ExternalLaunchSessionRegistry.register(
                                    mainOriginUrl = locatorUrl,
                                    headers = emptyMap(),
                                    externalSubtitles = parsedAux.subtitles,
                                    externalAudioTracks = parsedAux.audios,
                                    externalAttachments = parsedAux.attachments,
                                    tempStagingDir = stagingDir.takeIf { it.exists() },
                                )
                                val mediaKey = MediaKeys.smb(matchedSaved.id, parsed.relativePath)
                                ExternalParsedLaunchReady(
                                    request = PlayerLaunchRequest(
                                        rawUrl = locatorUrl,
                                        title = title,
                                        mediaKey = mediaKey,
                                        sourceKind = MediaSourceKind.SMB,
                                        providerId = "SMB",
                                        metadataBag = metadataBag,
                                        launchSessionToken = token,
                                        explicitStartPositionMs = explicitStartPositionMs,
                                        persistHistoryOverride = false,
                                    ),
                                    launchSessionToken = token,
                                    returnResult = returnResult,
                                    sanitizedOriginalUri = parsed.sanitizedUrl,
                                )
                            },
                        ),
                    )
                }
                // 带内嵌凭据或匿名/未命中已保存源：走纯内存 Ephemeral SMB 会话
                val ephemeralConn = SmbConnection(
                    id = "ephemeral_${UUID.randomUUID()}",
                    name = parsed.share,
                    host = parsed.host,
                    port = parsed.port,
                    share = parsed.share,
                    username = parsed.username,
                    password = parsed.password,
                    domain = parsed.domain,
                )
                val stagingDir = createStagingDir(context)
                return buildDirectExternalOutcome(
                    context = context,
                    extras = extras,
                    clipBuckets = clipBuckets,
                    privatePrefixes = privatePrefixes,
                    packageName = packageName,
                    stagingDir = stagingDir,
                    playUrl = parsed.sanitizedUrl,
                    sanitizedOriginUrl = parsed.sanitizedUrl,
                    contentUri = null,
                    title = title,
                    headers = emptyMap(),
                    ephemeralDirect = EphemeralDirectSource.Smb(
                        connection = ephemeralConn,
                        relativePath = parsed.relativePath,
                        sanitizedUrl = parsed.sanitizedUrl,
                    ),
                    explicitStartPositionMs = explicitStartPositionMs,
                    returnResult = returnResult,
                    metadataBag = metadataBag,
                )
            }
            "webdav", "webdavs", "dav", "davs", "http", "https" -> {
                val parsed = DirectNetworkUriParser.parse(rawUri.toString()) as? ParsedDirectNetworkUri.WebDavOrHttpAuth
                    ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Invalid network playback link")
                val title = resolveTitle(extras, context, rawUri, fallbackName = parsed.fileName)
                val callerHasAuthHeader = sanitizedHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }

                // 无内嵌凭据且调用方未自带 Authorization 头时，检测是否命中已保存 WebDAV 连接（命中必须显式确认防混淆代理人攻击）
                if (!parsed.hasInlineCredentials && !callerHasAuthHeader) {
                    val webDavList = savedWebDavConnections ?: runCatching {
                        WebDavConnectionRepositoryProvider.get(context.applicationContext).loadAll()
                    }.getOrDefault(emptyList())
                    val matchedSaved = DirectNetworkUriParser.matchSavedWebDavConnection(parsed, webDavList)
                    if (matchedSaved != null) {
                        // 已保存源确认严格限单目标，绝不解析外部 video_list 静默提权
                        return ExternalIntentParseOutcome.NeedsSavedSourceConfirmation(
                            pending = PendingSavedSourceConfirmation(
                                connectionName = matchedSaved.name,
                                sanitizedTargetPath = parsed.normalizedPath,
                                sourceKindLabel = "WebDAV",
                                returnResult = returnResult,
                                sanitizedOriginalUri = parsed.sanitizedUrl,
                                onConfirm = {
                                    val stagingDir = createStagingDir(context)
                                    val parsedAux = parseAuxiliaryResources(
                                        context = context,
                                        extras = extras,
                                        clipBuckets = clipBuckets,
                                        privatePrefixes = privatePrefixes,
                                        packageName = packageName,
                                        stagingDir = stagingDir,
                                    )
                                    val token = ExternalLaunchSessionRegistry.register(
                                        mainOriginUrl = parsed.playbackUrl,
                                        headers = sanitizedHeaders,
                                        externalSubtitles = parsedAux.subtitles,
                                        externalAudioTracks = parsedAux.audios,
                                        externalAttachments = parsedAux.attachments,
                                        tempStagingDir = stagingDir.takeIf { it.exists() },
                                    )
                                    val mediaKey = MediaKeys.webDav(matchedSaved.id, parsed.sanitizedUrl)
                                    ExternalParsedLaunchReady(
                                        request = PlayerLaunchRequest(
                                            rawUrl = parsed.playbackUrl,
                                            title = title,
                                            mediaKey = mediaKey,
                                            sourceKind = MediaSourceKind.WEBDAV,
                                            providerId = "WEBDAV",
                                            metadataBag = metadataBag,
                                            launchSessionToken = token,
                                            explicitStartPositionMs = explicitStartPositionMs,
                                            persistHistoryOverride = false,
                                        ),
                                        launchSessionToken = token,
                                        returnResult = returnResult,
                                        sanitizedOriginalUri = parsed.sanitizedUrl,
                                    )
                                },
                            ),
                        )
                    }
                }

                // 带内嵌凭据或显式 webdav(s)/dav(s) 直链：走纯内存 Ephemeral WebDAV 会话
                val mergedHeaders = LinkedHashMap<String, String>()
                parsed.authorizationHeader?.let { mergedHeaders["Authorization"] = it }
                for ((k, v) in sanitizedHeaders) {
                    if (mergedHeaders.keys.none { it.equals(k, ignoreCase = true) }) {
                        mergedHeaders[k] = v
                    }
                }
                val ephemeralWebDav = if (parsed.hasInlineCredentials || parsed.isExplicitWebDavScheme) {
                    EphemeralDirectSource.WebDav(
                        playbackUrl = parsed.playbackUrl,
                        sanitizedUrl = parsed.sanitizedUrl,
                        headers = mergedHeaders,
                    )
                } else {
                    null
                }
                val stagingDir = createStagingDir(context)
                // 当主链接为 Ephemeral WebDAV 时，严禁把内嵌 Authorization: Basic 混入 session.headers（仅允许经由 ephemeralWebDav 走父目录边界校验取出）
                val sessionHeaders = if (ephemeralWebDav != null) sanitizedHeaders else mergedHeaders
                return buildDirectExternalOutcome(
                    context = context,
                    extras = extras,
                    clipBuckets = clipBuckets,
                    privatePrefixes = privatePrefixes,
                    packageName = packageName,
                    stagingDir = stagingDir,
                    playUrl = parsed.playbackUrl,
                    sanitizedOriginUrl = parsed.sanitizedUrl,
                    contentUri = null,
                    title = title,
                    headers = sessionHeaders,
                    ephemeralDirect = ephemeralWebDav,
                    explicitStartPositionMs = explicitStartPositionMs,
                    returnResult = returnResult,
                    metadataBag = metadataBag,
                )
            }
            else -> return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported playback protocol")
        }
    }

    private fun buildDirectExternalOutcome(
        context: Context,
        extras: Bundle?,
        clipBuckets: ClipResourceBuckets,
        privatePrefixes: List<String>,
        packageName: String,
        stagingDir: File,
        playUrl: String,
        sanitizedOriginUrl: String,
        contentUri: String?,
        title: String,
        headers: Map<String, String>,
        ephemeralDirect: EphemeralDirectSource?,
        explicitStartPositionMs: Long?,
        returnResult: Boolean,
        metadataBag: PlaybackMetadataBag?,
    ): ExternalIntentParseOutcome.Ready {
        val aux = parseAuxiliaryResources(context, extras, clipBuckets, privatePrefixes, packageName, stagingDir)
        val token = ExternalLaunchSessionRegistry.register(
            mainOriginUrl = playUrl,
            headers = headers,
            externalSubtitles = aux.subtitles,
            externalAudioTracks = aux.audios,
            externalAttachments = aux.attachments,
            ephemeralDirectSource = ephemeralDirect,
            tempStagingDir = stagingDir.takeIf { it.exists() },
        )
        val mainKey = if (ephemeralDirect is EphemeralDirectSource.Smb) {
            ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(token, sanitizedOriginUrl)
        } else {
            buildExternalHttpOrLocalMediaKey(playUrl, sanitizedOriginUrl, contentUri)
        }
        val queue = parseVideoListQueue(
            context = context,
            extras = extras,
            clipVideos = clipBuckets.videos,
            privatePrefixes = privatePrefixes,
            packageName = packageName,
            mainPlayUrl = playUrl,
            mainContentUri = contentUri,
            mainTitle = title,
            mainKey = mainKey,
            mainMetadataBag = metadataBag,
            ephemeralDirect = ephemeralDirect,
            launchSessionToken = token,
        )
        return ExternalIntentParseOutcome.Ready(
            ExternalParsedLaunchReady(
                request = PlayerLaunchRequest(
                    rawUrl = playUrl,
                    title = title,
                    contentUri = contentUri,
                    mediaKey = mainKey,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                    metadataBag = metadataBag,
                    queue = queue,
                    launchSessionToken = token,
                    explicitStartPositionMs = explicitStartPositionMs,
                    persistHistoryOverride = false,
                ),
                launchSessionToken = token,
                returnResult = returnResult,
                sanitizedOriginalUri = sanitizedOriginUrl,
            ),
        )
    }

    internal fun extractMainUri(intent: Intent): Uri? = extractMainUri(context = null, intent = intent)

    internal fun extractMainUri(context: Context?, intent: Intent): Uri? = when (intent.action) {
        Intent.ACTION_VIEW -> intent.data ?: extractClipDataUris(intent).firstOrNull()
        Intent.ACTION_SEND -> {
            val streamUri = readParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            if (streamUri != null) {
                streamUri
            } else {
                extractClipDataUris(intent).firstOrNull()
                    ?: extractSharedUrlFromText(intent.getStringExtra(Intent.EXTRA_TEXT))
            }
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val rawCandidates = (readParcelableUriList(intent, Intent.EXTRA_STREAM) + extractClipDataUris(intent))
                .distinctBy { it.toString() }
            val candidates = if (context != null) {
                rawCandidates.filterNot { ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, it) }
            } else {
                rawCandidates
            }
            if (candidates.isEmpty()) {
                null
            } else if (context != null) {
                // 多选分享视频 + 字幕时，优先挑首个视频条目作为主播放目标
                candidates.firstOrNull { uri -> classifyClipResource(context, uri) == ClipKind.VIDEO }
                    ?: candidates.first()
            } else {
                candidates.first()
            }
        }
        else -> null
    }

    /** 纯 JVM 可测：从 `ACTION_SEND` `text/plain` 中提取单条合规网络媒体 URL 字符串，拒绝普通纯文本（兼容未编码 `[字幕组]` 路径）。 */
    internal fun extractSharedUrlString(rawText: String?): String? {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 4096) return null
        val match = SHARED_NETWORK_URL_REGEX.find(trimmed) ?: return null
        var candidate = match.value.trimEnd('.', ',', ';', ')', '>', '"', '\'')
        while (candidate.endsWith(']') && candidate.count { it == ']' } > candidate.count { it == '[' }) {
            candidate = candidate.dropLast(1)
        }
        val scheme = candidate.substringBefore("://", "").lowercase()
        if (scheme !in ALLOWED_SHARED_TEXT_SCHEMES) return null
        return candidate.takeIf { DirectNetworkUriParser.parse(candidate) != null }
    }

    /** 仅从 `ACTION_SEND` `text/plain` 中提取单条合规网络媒体 URL，拒绝普通纯文本。 */
    internal fun extractSharedUrlFromText(rawText: String?): Uri? =
        extractSharedUrlString(rawText)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    private enum class ClipKind { VIDEO, SUBTITLE, AUDIO, DANMAKU, UNKNOWN }

    private data class ClipResourceBuckets(
        val subtitles: List<Uri> = emptyList(),
        val audios: List<Uri> = emptyList(),
        val danmaku: List<Uri> = emptyList(),
        val videos: List<Uri> = emptyList(),
    )

    private fun extractClipDataUris(intent: Intent): List<Uri> {
        val clip = runCatching { intent.clipData }.getOrNull() ?: return emptyList()
        val count = minOf(clip.itemCount, MAX_CLIPDATA_SCAN_ITEMS)
        if (count <= 0) return emptyList()
        val out = ArrayList<Uri>(count)
        for (i in 0 until count) {
            runCatching { clip.getItemAt(i)?.uri }.getOrNull()?.let { out += it }
        }
        return out
    }

    private fun collectClipAndMultiShareResources(
        context: Context,
        intent: Intent,
        mainUri: Uri,
    ): ClipResourceBuckets {
        val raw = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            raw += readParcelableUriList(intent, Intent.EXTRA_STREAM)
        }
        raw += extractClipDataUris(intent)
        if (raw.isEmpty()) return ClipResourceBuckets()

        val mainStr = mainUri.toString()
        val subs = mutableListOf<Uri>()
        val audios = mutableListOf<Uri>()
        val danmaku = mutableListOf<Uri>()
        val videos = mutableListOf<Uri>()
        val seen = HashSet<String>()

        var scanned = 0
        for (uri in raw) {
            if (scanned >= MAX_CLIPDATA_SCAN_ITEMS) break
            scanned++
            val uriStr = uri.toString()
            if (!seen.add(uriStr)) continue
            if (uriStr == mainStr) {
                videos += uri
                continue
            }
            when (classifyClipResource(context, uri)) {
                ClipKind.SUBTITLE -> if (subs.size < MAX_EXTERNAL_SUB_ITEMS) subs += uri
                ClipKind.AUDIO -> if (audios.size < MAX_EXTERNAL_AUDIO_ITEMS) audios += uri
                ClipKind.DANMAKU -> if (danmaku.size < MAX_EXTERNAL_DANMAKU_ITEMS) danmaku += uri
                ClipKind.VIDEO -> if (videos.size < MAX_EXTERNAL_VIDEO_LIST_ITEMS) videos += uri
                ClipKind.UNKNOWN -> Unit
            }
        }
        return ClipResourceBuckets(
            subtitles = subs,
            audios = audios,
            danmaku = danmaku,
            videos = videos,
        )
    }

    private fun classifyClipResource(context: Context, uri: Uri): ClipKind {
        // 前置拦截指向自家 FileProvider / ContentProvider 的恶意 URI，绝不对其触发 contentResolver.query/getType
        if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return ClipKind.UNKNOWN
        val name = if (uri.scheme.equals("content", ignoreCase = true)) {
            resolveDisplayName(context, uri).ifBlank { uri.lastPathSegment.orEmpty() }
        } else {
            uri.lastPathSegment?.let(::decodeUrlComponentPreservingPlus).orEmpty()
        }
        val lowerName = name.lowercase()
        if (SubtitleFormatSniffer.extractKnownSubtitleExtension(name) != null) return ClipKind.SUBTITLE
        if (lowerName.endsWith(".xml") || lowerName.endsWith(".danmaku.json")) return ClipKind.DANMAKU
        val ext = lowerName.substringAfterLast('.', "")
        if (ext in EXTERNAL_AUDIO_EXTENSIONS) return ClipKind.AUDIO
        if (isVideoFile(name)) return ClipKind.VIDEO

        val mime = if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
        } else {
            ""
        }
        return when {
            mime.startsWith("video/") -> ClipKind.VIDEO
            mime.startsWith("audio/") -> ClipKind.AUDIO
            mime in SUBTITLE_MIME_TYPES -> ClipKind.SUBTITLE
            mime == "text/xml" || mime == "application/xml" -> ClipKind.DANMAKU
            else -> ClipKind.UNKNOWN
        }
    }

    private data class ParsedAuxiliaryResources(
        val subtitles: List<ExternalInitialSubtitle>,
        val audios: List<ExternalInitialAudio>,
        val attachments: List<ExternalMediaAttachment>,
    )

    private fun parseAuxiliaryResources(
        context: Context,
        extras: Bundle?,
        clipBuckets: ClipResourceBuckets,
        privatePrefixes: List<String>,
        packageName: String,
        stagingDir: File,
    ): ParsedAuxiliaryResources {
        val subs = parseExternalSubtitles(context, extras, clipBuckets.subtitles, privatePrefixes, packageName)
        val audios = parseExternalAudios(context, extras, clipBuckets.audios, privatePrefixes, packageName)
        val danmaku = parseExternalDanmakuAttachments(context, extras, clipBuckets.danmaku, privatePrefixes, packageName, stagingDir)
        return ParsedAuxiliaryResources(subs, audios, danmaku)
    }

    private fun parseExternalSubtitles(
        context: Context,
        extras: Bundle?,
        clipSubtitles: List<Uri>,
        privatePrefixes: List<String>,
        packageName: String,
    ): List<ExternalInitialSubtitle> {
        val rawUris = mutableListOf<Uri>()
        if (extras != null) {
            rawUris += readUriList(extras, "subs")
            rawUris += readUriList(extras, "subtitles")
            readSingleUri(extras, "subtitles_location")?.let { rawUris += it }
            readSingleUri(extras, "subtitle")?.let { rawUris += it }
            readSingleUri(extras, "sub")?.let { rawUris += it }
            readSingleUri(extras, "subs_uri")?.let { rawUris += it }
            readSingleUri(extras, "subtitle_uri")?.let { rawUris += it }
        }
        rawUris += clipSubtitles
        if (rawUris.isEmpty()) return emptyList()

        val enabledRawList = if (extras != null) readUriList(extras, "subs.enable") else emptyList()
        val enabledSet = enabledRawList.flatMap { u ->
            val s = u.toString()
            listOfNotNull(s, decodeUrlComponentPreservingPlus(s), u.path)
        }.toSet()
        val names = if (extras != null) readStringArray(extras, "subs.name") else emptyList()
        val fileNames = if (extras != null) readStringArray(extras, "subs.filename") else emptyList()

        val out = ArrayList<ExternalInitialSubtitle>(minOf(rawUris.size, MAX_EXTERNAL_SUB_ITEMS))
        val seen = HashSet<String>()
        for ((idx, uri) in rawUris.withIndex()) {
            if (out.size >= MAX_EXTERNAL_SUB_ITEMS) break
            val rawStr = uri.toString()
            if (!seen.add(rawStr)) continue
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val explicitLabel = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
            val explicitFileName = fileNames.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
            val resolved = resolveSubtitleDisplayNameAndExtension(
                explicitLabel = explicitLabel,
                explicitFileName = explicitFileName,
                fallbackName = validated.fallbackName,
                index = idx,
            )
            val isEnabled = rawStr in enabledSet ||
                decodeUrlComponentPreservingPlus(rawStr) in enabledSet ||
                validated.playUriOrPath in enabledSet
            out += ExternalInitialSubtitle(
                displayName = resolved.first,
                uriOrPath = validated.playUriOrPath,
                contentUri = validated.contentUri,
                enabled = isEnabled,
                isRemoteHttp = validated.isRemoteHttp,
                formatExtension = resolved.second,
            )
        }
        return out
    }

    /** 纯 JVM 可测：将字幕展示名（`subs.name`）与真实字幕扩展名（`subs.filename` → URI 路径 → 白名单校验）彻底解耦。 */
    internal fun resolveSubtitleDisplayNameAndExtension(
        explicitLabel: String?,
        explicitFileName: String?,
        fallbackName: String,
        index: Int,
    ): Pair<String, String?> {
        val ext = SubtitleFormatSniffer.extractKnownSubtitleExtension(explicitFileName)
            ?: SubtitleFormatSniffer.extractKnownSubtitleExtension(fallbackName)
            ?: SubtitleFormatSniffer.extractKnownSubtitleExtension(explicitLabel)
        val displayName = explicitLabel
            ?: explicitFileName
            ?: fallbackName.takeIf { it.isNotBlank() }
            ?: "subtitle_${index + 1}.${ext ?: "srt"}"
        return displayName to ext
    }

    private fun parseExternalAudios(
        context: Context,
        extras: Bundle?,
        clipAudios: List<Uri>,
        privatePrefixes: List<String>,
        packageName: String,
    ): List<ExternalInitialAudio> {
        val rawUris = mutableListOf<Uri>()
        if (extras != null) {
            rawUris += readUriList(extras, "audios")
            rawUris += readUriList(extras, "audio_tracks")
            readSingleUri(extras, "audio")?.let { rawUris += it }
            readSingleUri(extras, "audio_uri")?.let { rawUris += it }
        }
        rawUris += clipAudios
        if (rawUris.isEmpty()) return emptyList()

        val names = if (extras != null) readStringArray(extras, "audios.name") else emptyList()
        val fileNames = if (extras != null) readStringArray(extras, "audios.filename") else emptyList()
        val out = ArrayList<ExternalInitialAudio>(minOf(rawUris.size, MAX_EXTERNAL_AUDIO_ITEMS))
        val seen = HashSet<String>()
        for ((idx, uri) in rawUris.withIndex()) {
            if (out.size >= MAX_EXTERNAL_AUDIO_ITEMS) break
            val rawStr = uri.toString()
            if (!seen.add(rawStr)) continue
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val displayName = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: fileNames.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: validated.fallbackName.ifBlank { "External Audio ${idx + 1}" }
            out += ExternalInitialAudio(
                displayName = displayName,
                uriOrPath = validated.playUriOrPath,
                contentUri = validated.contentUri,
                isRemoteHttp = validated.isRemoteHttp,
            )
        }
        return out
    }

    private fun parseExternalDanmakuAttachments(
        context: Context,
        extras: Bundle?,
        clipDanmaku: List<Uri>,
        privatePrefixes: List<String>,
        packageName: String,
        stagingDir: File,
    ): List<ExternalMediaAttachment> {
        val uris = buildList {
            if (extras != null) {
                readSingleUri(extras, "danmaku")?.let(::add)
                readSingleUri(extras, "danmaku_url")?.let(::add)
                readSingleUri(extras, "danmaku_uri")?.let(::add)
            }
            addAll(clipDanmaku)
        }.distinctBy { it.toString() }.take(MAX_EXTERNAL_DANMAKU_ITEMS)
        if (uris.isEmpty()) return emptyList()

        val out = ArrayList<ExternalMediaAttachment>(uris.size)
        for ((idx, uri) in uris.withIndex()) {
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val name = validated.fallbackName.ifBlank { "external_danmaku_${idx + 1}.xml" }
            val fmtHint = name.substringAfterLast('.', "").lowercase()
            if (validated.isRemoteHttp) {
                if (!uri.encodedUserInfo.isNullOrEmpty()) continue
                out += ExternalMediaAttachment(
                    role = "danmaku",
                    displayName = name,
                    formatHint = fmtHint,
                    remoteUrl = validated.playUriOrPath,
                )
            } else {
                // 本地/content:// 弹幕立即有界拷贝到会话暂存目录，仅向扩展暴露受控 openBytes（绝不暴露裸路径）
                val staged = stageBoundedDanmakuFile(
                    context = context,
                    contentUri = validated.contentUri,
                    canonicalLocalPath = validated.playUriOrPath.takeIf { validated.contentUri == null },
                    stagingDir = stagingDir,
                    index = idx,
                ) ?: continue
                out += ExternalMediaAttachment(
                    role = "danmaku",
                    displayName = name,
                    formatHint = fmtHint,
                    openBytes = { maxBytes ->
                        readBoundedFileBytes(staged, minOf(maxBytes, MAX_EXTERNAL_DANMAKU_STAGE_BYTES))
                    },
                )
            }
        }
        return out
    }

    private fun parseVideoListQueue(
        context: Context,
        extras: Bundle?,
        clipVideos: List<Uri>,
        privatePrefixes: List<String>,
        packageName: String,
        mainPlayUrl: String,
        mainContentUri: String?,
        mainTitle: String,
        mainKey: String,
        mainMetadataBag: PlaybackMetadataBag?,
        ephemeralDirect: EphemeralDirectSource?,
        launchSessionToken: String,
    ): PlaybackQueue? {
        val extraVideoList = if (extras != null) readUriList(extras, "video_list") else emptyList()
        val rawUris = if (extraVideoList.size > 1) extraVideoList else clipVideos
        if (rawUris.size <= 1) return null

        val names = if (extras != null && extraVideoList.size > 1) readStringArray(extras, "video_list.name") else emptyList()
        val fileNames = if (extras != null && extraVideoList.size > 1) readStringArray(extras, "video_list.filename") else emptyList()

        val items = ArrayList<PlayableMedia>(minOf(rawUris.size, MAX_EXTERNAL_VIDEO_LIST_ITEMS))
        var matchedIndex = -1

        for ((idx, uri) in rawUris.withIndex()) {
            if (items.size >= MAX_EXTERNAL_VIDEO_LIST_ITEMS) break

            // P2-11：仅当主会话本身为 Ephemeral SMB/WebDAV 时，放行严格同源同共享/同目录且无冲突凭据的队列项
            val ephemeralItem = validateSameOriginEphemeralQueueUri(
                uri = uri,
                ephemeralDirect = ephemeralDirect,
                launchSessionToken = launchSessionToken,
            )
            if (ephemeralItem != null) {
                val (itemPlayUrl, itemKey, fallbackName) = ephemeralItem
                val itemTitle = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: fileNames.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: fallbackName.ifBlank { "Episode ${idx + 1}" }
                val isMain = matchedIndex < 0 && itemPlayUrl == mainPlayUrl
                if (isMain) matchedIndex = items.size
                items += PlayableMedia(
                    url = itemPlayUrl,
                    title = if (isMain && mainTitle.isNotBlank()) mainTitle else itemTitle,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                    contentUri = null,
                    mediaKey = if (isMain) mainKey else itemKey,
                    metadataBag = if (isMain) mainMetadataBag else null,
                )
                continue
            }

            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val itemTitle = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: fileNames.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: validated.fallbackName.ifBlank { "Episode ${idx + 1}" }
            val cleanItemUrl = if (validated.isRemoteHttp) {
                ExternalUriSecurityPolicy.stripUrlSecrets(validated.playUriOrPath)
            } else {
                validated.playUriOrPath
            }
            // 严格精确比对完整 URL / contentUri（且仅首个命中标为主集），防止 `?id=101` 与 `?id=102` 全部误标为主集
            val isMain = matchedIndex < 0 && (
                (mainContentUri != null && validated.contentUri == mainContentUri) ||
                    validated.playUriOrPath == mainPlayUrl
                )
            if (isMain) {
                matchedIndex = items.size
            }
            items += PlayableMedia(
                url = validated.playUriOrPath,
                title = if (isMain && mainTitle.isNotBlank()) mainTitle else itemTitle,
                sourceKind = MediaSourceKind.EXTERNAL,
                providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                contentUri = validated.contentUri,
                mediaKey = if (isMain) mainKey else buildExternalHttpOrLocalMediaKey(
                    validated.playUriOrPath,
                    cleanItemUrl,
                    validated.contentUri,
                ),
                metadataBag = if (isMain) mainMetadataBag else null,
            )
        }
        if (items.size <= 1) return null
        if (matchedIndex < 0) {
            items.add(
                0,
                PlayableMedia(
                    url = mainPlayUrl,
                    title = mainTitle,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                    contentUri = mainContentUri,
                    mediaKey = mainKey,
                    metadataBag = mainMetadataBag,
                ),
            )
            matchedIndex = 0
        }
        val anchor = items[matchedIndex]
        return anchor.withPlaybackQueue(items, matchedIndex, maxItems = MAX_EXTERNAL_VIDEO_LIST_ITEMS).playbackQueue
    }

    private fun validateSameOriginEphemeralQueueUri(
        uri: Uri,
        ephemeralDirect: EphemeralDirectSource?,
        launchSessionToken: String,
    ): Triple<String, String, String>? {
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (ephemeralDirect) {
            is EphemeralDirectSource.Smb -> {
                if (scheme != "smb") return null
                val resolved = ExternalLaunchSessionRegistry.resolveEphemeralSmbTarget(
                    token = launchSessionToken,
                    targetUrl = uri.toString(),
                ) ?: return null
                val name = resolved.relativePath.substringAfterLast('/')
                Triple(
                    resolved.sanitizedUrl,
                    ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(launchSessionToken, resolved.sanitizedUrl),
                    name,
                )
            }
            is EphemeralDirectSource.WebDav -> {
                if (scheme !in setOf("webdav", "webdavs", "dav", "davs", "http", "https")) return null
                val resolved = ExternalLaunchSessionRegistry.resolveEphemeralWebDavTarget(
                    token = launchSessionToken,
                    targetUrl = uri.toString(),
                ) ?: return null
                val name = DirectNetworkUriParser.parse(resolved.sanitizedUrl)?.fileName.orEmpty()
                Triple(
                    resolved.playbackUrl,
                    buildExternalHttpOrLocalMediaKey(resolved.playbackUrl, resolved.sanitizedUrl, null),
                    name,
                )
            }
            null -> null
        }
    }

    private data class ValidatedAuxiliaryUri(
        val playUriOrPath: String,
        val contentUri: String?,
        val fallbackName: String,
        val isRemoteHttp: Boolean,
    )

    private fun validateAuxiliaryUri(
        context: Context,
        uri: Uri,
        privatePrefixes: List<String>,
        packageName: String,
    ): ValidatedAuxiliaryUri? {
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (scheme) {
            "content" -> {
                if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return null
                val raw = uri.toString()
                val name = resolveDisplayName(context, uri).ifBlank { uri.lastPathSegment.orEmpty() }
                ValidatedAuxiliaryUri(playUriOrPath = raw, contentUri = raw, fallbackName = name, isRemoteHttp = false)
            }
            "file" -> {
                val canonical = ExternalUriSecurityPolicy.validateLocalFilePath(uri.path, packageName, privatePrefixes)
                    ?: return null
                ValidatedAuxiliaryUri(
                    playUriOrPath = canonical.path,
                    contentUri = null,
                    fallbackName = canonical.name,
                    isRemoteHttp = false,
                )
            }
            "http", "https" -> {
                // 统一走 DirectNetworkUriParser 定向编码器（兼容未编码 `[` `]` / 空格 / Unicode，仍严拒内嵌 userInfo 与路径穿越）
                val (sanitizedUrl, fileName) = DirectNetworkUriParser.sanitizeAuxiliaryHttpUrl(uri.toString())
                    ?: return null
                ValidatedAuxiliaryUri(
                    playUriOrPath = sanitizedUrl,
                    contentUri = null,
                    fallbackName = fileName,
                    isRemoteHttp = true,
                )
            }
            else -> null
        }
    }

    private fun stageBoundedDanmakuFile(
        context: Context,
        contentUri: String?,
        canonicalLocalPath: String?,
        stagingDir: File,
        index: Int,
    ): File? = runCatching {
        stagingDir.mkdirs()
        val dest = File(stagingDir, "danmaku_$index.tmp")
        val input: InputStream = when {
            contentUri != null -> context.contentResolver.openInputStream(Uri.parse(contentUri)) ?: return null
            canonicalLocalPath != null -> FileInputStream(File(canonicalLocalPath))
            else -> return null
        }
        input.use { ins ->
            dest.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_EXTERNAL_DANMAKU_STAGE_BYTES) {
                        runCatching { dest.delete() }
                        return null
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        if (dest.length() <= 0L) {
            runCatching { dest.delete() }
            null
        } else {
            dest
        }
    }.getOrNull()

    private fun readBoundedFileBytes(file: File, maxBytes: Long): ByteArray? = runCatching {
        if (!file.isFile || !file.canRead() || file.length() > maxBytes) return null
        file.readBytes().takeIf { it.isNotEmpty() && it.size.toLong() <= maxBytes }
    }.getOrNull()

    private fun buildExternalHttpOrLocalMediaKey(
        playUrl: String,
        sanitizedUrl: String,
        contentUri: String?,
    ): String {
        if (!contentUri.isNullOrBlank()) return MediaKeys.external(contentUri)
        val rawQuery = playUrl.substringAfter('?', "").substringBefore('#')
        if (rawQuery.isEmpty() || (!playUrl.startsWith("http://", ignoreCase = true) && !playUrl.startsWith("https://", ignoreCase = true))) {
            return MediaKeys.external(sanitizedUrl)
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(rawQuery.toByteArray(Charsets.UTF_8))
        val shortHex = digest.take(4).joinToString("") { "%02x".format(it) }
        return MediaKeys.external("$sanitizedUrl#$shortHex")
    }

    private fun createStagingDir(context: Context): File =
        File(File(context.cacheDir, ExternalLaunchSessionRegistry.STAGING_ROOT_DIR_NAME), UUID.randomUUID().toString())

    internal fun parseExplicitStartPositionMs(extras: Bundle?): Long? {
        if (extras == null) return null
        if (readBooleanExtra(extras, "from_start")) return 0L
        for (key in POSITION_EXTRA_KEYS) {
            if (!extras.containsKey(key)) continue
            @Suppress("DEPRECATION")
            val raw = runCatching { extras.get(key) }.getOrNull() ?: continue
            val ms = when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            } ?: continue
            if (ms in 0L..MAX_START_POSITION_MS) return ms
        }
        return null
    }

    internal fun parseCallerHeaders(extras: Bundle?): Map<String, String> {
        if (extras == null) return emptyMap()
        val combined = LinkedHashMap<String, String>()

        // 1. 低优先级单键兼容（仅明确安全的 3 个标准头，绝不放开模糊单键如 auth/token）
        for ((extraKey, canonicalName) in STANDALONE_HEADER_EXTRA_KEYS) {
            readStringExtra(extras, extraKey)?.let { combined[canonicalName] = it }
        }

        // 2. 标准头集合：android.media.intent.extra.HTTP_HEADERS / http_headers / headers（高优覆盖单键）
        for (key in HEADER_COLLECTION_KEYS) {
            if (!extras.containsKey(key)) continue
            @Suppress("DEPRECATION")
            val raw = runCatching { extras.get(key) }.getOrNull() ?: continue
            when (raw) {
                is Bundle -> {
                    for (bk in raw.keySet()) {
                        val v = raw.getString(bk) ?: continue
                        combined[bk] = v
                    }
                }
                is Map<*, *> -> {
                    for ((mk, mv) in raw) {
                        val ks = mk as? String ?: continue
                        val vs = mv as? String ?: continue
                        combined[ks] = vs
                    }
                }
                is Array<*> -> {
                    val strArr = raw.filterIsInstance<String>()
                    var i = 0
                    while (i + 1 < strArr.size) {
                        combined[strArr[i]] = strArr[i + 1]
                        i += 2
                    }
                }
                is List<*> -> {
                    val strList = raw.filterIsInstance<String>()
                    var i = 0
                    while (i + 1 < strList.size) {
                        combined[strList[i]] = strList[i + 1]
                        i += 2
                    }
                }
            }
        }
        return ExternalHeaderSanitizer.sanitize(combined)
    }

    internal fun parseExternalMetadataBag(extras: Bundle?): PlaybackMetadataBag? {
        if (extras == null) return null
        val externalIds = LinkedHashMap<String, String>()
        val idKeyMap = listOf(
            "bangumi_id" to ExternalIdKeys.BANGUMI,
            "tmdb_id" to ExternalIdKeys.TMDB,
            "imdb_id" to ExternalIdKeys.IMDB,
            "anidb_id" to ExternalIdKeys.ANIDB,
            "anilist_id" to ExternalIdKeys.ANILIST,
            "mal_id" to ExternalIdKeys.MAL,
            "douban_id" to ExternalIdKeys.DOUBAN,
        )
        for ((extraKey, ns) in idKeyMap) {
            val rawVal = readStringOrNumberExtra(extras, extraKey)
                ?.trim()
                ?.take(MAX_EXTERNAL_ID_LEN)
                ?.takeIf { it.isNotEmpty() && VALID_EXTERNAL_ID_REGEX.matches(it) }
                ?: continue
            externalIds[ns] = rawVal
        }
        val seriesTitle = (readStringExtra(extras, "series_title") ?: readStringExtra(extras, "show_title"))
            ?.trim()
            ?.take(MAX_METADATA_STRING_LEN)
            ?.takeIf { it.isNotEmpty() }
        val episodeNumber = (readIntExtra(extras, "episode") ?: readIntExtra(extras, "episode_number"))
            ?.takeIf { it in 1..10_000 }
        val episodeOffset = readIntExtra(extras, "episode_offset")?.takeIf { it in -5_000..5_000 }

        if (externalIds.isEmpty() && seriesTitle == null && episodeNumber == null && episodeOffset == null) {
            return null
        }
        return PlaybackMetadataBag(
            externalIds = externalIds,
            seriesTitle = seriesTitle,
            episodeNumber = episodeNumber,
            episodeOffset = episodeOffset,
            sourceProviderId = ExternalMediaSourceProvider.PROVIDER_ID,
        )
    }

    private fun resolveTitle(
        extras: Bundle?,
        context: Context,
        uri: Uri,
        fallbackName: String,
    ): String {
        val fromExtras = readStringExtra(extras, "title")
            ?: readStringExtra(extras, Intent.EXTRA_TITLE)
            ?: readStringExtra(extras, "video_title")
            ?: readStringExtra(extras, "extra_title")
            ?: readStringExtra(extras, "name")
            ?: readStringExtra(extras, "filename")
        if (!fromExtras.isNullOrBlank()) return fromExtras.trim().take(256)
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = resolveDisplayName(context, uri)
            if (queried.isNotBlank()) return queried
        }
        val cleanFallback = decodeUrlComponentPreservingPlus(fallbackName.substringBefore('?').substringBefore('#'))
        return cleanFallback.ifBlank { "Video" }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else ""
        } ?: ""
    }.getOrDefault("")

    private fun readBooleanExtra(extras: Bundle?, key: String): Boolean {
        if (extras == null || !extras.containsKey(key)) return false
        @Suppress("DEPRECATION")
        val v = runCatching { extras.get(key) }.getOrNull() ?: return false
        return when (v) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            is Number -> v.toInt() != 0
            else -> false
        }
    }

    private fun readStringExtra(extras: Bundle?, key: String): String? {
        if (extras == null || !extras.containsKey(key)) return null
        return runCatching { extras.getString(key) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun readStringOrNumberExtra(extras: Bundle, key: String): String? {
        if (!extras.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return when (val v = runCatching { extras.get(key) }.getOrNull()) {
            is String -> v
            is Int, is Long -> v.toString()
            else -> null
        }
    }

    private fun readIntExtra(extras: Bundle, key: String): Int? {
        if (!extras.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return when (val v = runCatching { extras.get(key) }.getOrNull()) {
            is Int -> v
            is Long -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun readStringArray(extras: Bundle, key: String): List<String> {
        if (!extras.containsKey(key)) return emptyList()
        runCatching { extras.getStringArray(key) }.getOrNull()?.let { return it.toList() }
        runCatching { extras.getStringArrayList(key) }.getOrNull()?.let { return it }
        return emptyList()
    }

    private fun readSingleUri(extras: Bundle, key: String): Uri? {
        if (!extras.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return when (val v = runCatching { extras.get(key) }.getOrNull()) {
            is Uri -> v
            is String -> v.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
            else -> null
        }
    }

    private fun readUriList(extras: Bundle, key: String): List<Uri> {
        if (!extras.containsKey(key)) return emptyList()
        val result = mutableListOf<Uri>()
        @Suppress("DEPRECATION")
        val raw = runCatching { extras.get(key) }.getOrNull() ?: return emptyList()
        when (raw) {
            is Array<*> -> {
                for (item in raw) {
                    when (item) {
                        is Uri -> result += item
                        is String -> item.trim().takeIf { it.isNotEmpty() }?.let { s ->
                            runCatching { Uri.parse(s) }.getOrNull()?.let { result += it }
                        }
                    }
                }
            }
            is List<*> -> {
                for (item in raw) {
                    when (item) {
                        is Uri -> result += item
                        is String -> item.trim().takeIf { it.isNotEmpty() }?.let { s ->
                            runCatching { Uri.parse(s) }.getOrNull()?.let { result += it }
                        }
                    }
                }
            }
            is Uri -> result += raw
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.let { s ->
                runCatching { Uri.parse(s) }.getOrNull()?.let { result += it }
            }
        }
        return result
    }

    private fun readParcelableUriList(intent: Intent, key: String): List<Uri> =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
            }
        }.getOrDefault(emptyList())

    private fun <T : Parcelable> readParcelableExtra(intent: Intent, key: String, clazz: Class<T>): T? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, clazz)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(key)
            }
        }.getOrNull()

    // 严限明确毫秒语义键，不接单位歧义的 seek_time / start_time
    private val POSITION_EXTRA_KEYS = listOf("position", "start_position", "extra_position", "resume_position", "seek")
    private val HEADER_COLLECTION_KEYS = listOf("android.media.intent.extra.HTTP_HEADERS", "http_headers", "headers")
    private val STANDALONE_HEADER_EXTRA_KEYS = listOf(
        "User-Agent" to "User-Agent",
        "user-agent" to "User-Agent",
        "Referer" to "Referer",
        "referer" to "Referer",
        "Cookie" to "Cookie",
        "cookie" to "Cookie",
    )
    private val EXTERNAL_AUDIO_EXTENSIONS = setOf(
        "mka", "aac", "ac3", "eac3", "flac", "mp3", "opus", "ogg", "oga", "wav", "m4a", "dts", "thd", "wma",
    )
    private val SUBTITLE_MIME_TYPES = setOf(
        "application/x-subrip",
        "text/vtt",
        "text/x-ssa",
        "text/x-ass",
        "application/x-ass",
    )
    private val ALLOWED_SHARED_TEXT_SCHEMES = setOf("http", "https", "smb", "webdav", "webdavs", "dav", "davs")
    private val SHARED_NETWORK_URL_REGEX = Regex("""(?i)\b(?:https?|smb|webdavs?|davs?)://[^\s<>"']+""")
    private val VALID_EXTERNAL_ID_REGEX = Regex("""^[A-Za-z0-9._:-]{1,64}$""")
}
