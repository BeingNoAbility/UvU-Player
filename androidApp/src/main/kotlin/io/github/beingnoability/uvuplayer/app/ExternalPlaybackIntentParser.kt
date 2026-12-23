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
private const val MAX_METADATA_STRING_LEN = 160
private const val MAX_EXTERNAL_ID_LEN = 64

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
 * 外部调用方 Intent 全协议解析器（兼容 MX Player / VLC / Jellyfin / Emby / Kodi / Kazumi / Aniyomi / 文件管理器）：
 * - 全段包 `runCatching` 免疫恶意 `BadParcelableException`；
 * - 严格套用 `ExternalUriSecurityPolicy`（禁自家 `FileProvider` `content://`、规范化 `file://` 黑名单）与 `ExternalHeaderSanitizer`；
 * - 所有外部敏感数据仅驻 `ExternalLaunchSessionRegistry` 内存态，默认 `persistHistoryOverride = false`；
 * - 命中已保存 SMB / WebDAV 连接且无内嵌凭据时，强制返回 `NeedsSavedSourceConfirmation` 交由防点击劫持弹窗确认。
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
        val rawUri = extractMainUri(intent)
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
                return buildDirectExternalOutcome(
                    context = context,
                    extras = extras,
                    privatePrefixes = privatePrefixes,
                    packageName = packageName,
                    stagingDir = stagingDir,
                    playUrl = parsed.playbackUrl,
                    sanitizedOriginUrl = parsed.sanitizedUrl,
                    contentUri = null,
                    title = title,
                    headers = mergedHeaders,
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
        val aux = parseAuxiliaryResources(context, extras, privatePrefixes, packageName, stagingDir)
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
            privatePrefixes = privatePrefixes,
            packageName = packageName,
            mainPlayUrl = playUrl,
            mainContentUri = contentUri,
            mainTitle = title,
            mainKey = mainKey,
            mainMetadataBag = metadataBag,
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

    internal fun extractMainUri(intent: Intent): Uri? = when (intent.action) {
        Intent.ACTION_VIEW -> intent.data
        Intent.ACTION_SEND -> {
            val streamUri = readParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            if (streamUri != null) {
                streamUri
            } else {
                extractSharedUrlFromText(intent.getStringExtra(Intent.EXTRA_TEXT))
            }
        }
        else -> null
    }

    /** 纯 JVM 可测：从 `ACTION_SEND` `text/plain` 中提取单条合规网络媒体 URL 字符串，拒绝普通纯文本。 */
    internal fun extractSharedUrlString(rawText: String?): String? {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 4096) return null
        val match = SHARED_NETWORK_URL_REGEX.find(trimmed) ?: return null
        val candidate = match.value.trimEnd('.', ',', ';', ')', ']', '>', '"', '\'')
        val parsed = runCatching { java.net.URI(candidate) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        return candidate.takeIf { scheme in ALLOWED_SHARED_TEXT_SCHEMES && !parsed.host.isNullOrBlank() }
    }

    /** 仅从 `ACTION_SEND` `text/plain` 中提取单条合规网络媒体 URL，拒绝普通纯文本。 */
    internal fun extractSharedUrlFromText(rawText: String?): Uri? =
        extractSharedUrlString(rawText)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    private data class ParsedAuxiliaryResources(
        val subtitles: List<ExternalInitialSubtitle>,
        val audios: List<ExternalInitialAudio>,
        val attachments: List<ExternalMediaAttachment>,
    )

    private fun parseAuxiliaryResources(
        context: Context,
        extras: Bundle?,
        privatePrefixes: List<String>,
        packageName: String,
        stagingDir: File,
    ): ParsedAuxiliaryResources {
        if (extras == null) return ParsedAuxiliaryResources(emptyList(), emptyList(), emptyList())
        val subs = parseExternalSubtitles(context, extras, privatePrefixes, packageName)
        val audios = parseExternalAudios(context, extras, privatePrefixes, packageName)
        val danmaku = parseExternalDanmakuAttachments(context, extras, privatePrefixes, packageName, stagingDir)
        return ParsedAuxiliaryResources(subs, audios, danmaku)
    }

    private fun parseExternalSubtitles(
        context: Context,
        extras: Bundle,
        privatePrefixes: List<String>,
        packageName: String,
    ): List<ExternalInitialSubtitle> {
        val rawUris = mutableListOf<Uri>()
        rawUris += readUriList(extras, "subs")
        readSingleUri(extras, "subtitles_location")?.let { rawUris += it }
        readSingleUri(extras, "subtitle")?.let { rawUris += it }
        readSingleUri(extras, "sub")?.let { rawUris += it }
        if (rawUris.isEmpty()) return emptyList()

        val enabledSet = readUriList(extras, "subs.enable").map { it.toString() }.toSet()
        val names = readStringArray(extras, "subs.name")
        val fileNames = readStringArray(extras, "subs.filename")

        val out = ArrayList<ExternalInitialSubtitle>(minOf(rawUris.size, MAX_EXTERNAL_SUB_ITEMS))
        val seen = HashSet<String>()
        for ((idx, uri) in rawUris.withIndex()) {
            if (out.size >= MAX_EXTERNAL_SUB_ITEMS) break
            val rawStr = uri.toString()
            if (!seen.add(rawStr)) continue
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val explicitName = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: fileNames.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
            val fallbackName = validated.fallbackName.ifBlank { "subtitle_${idx + 1}.srt" }
            val displayName = if (explicitName != null && '.' in explicitName) {
                explicitName
            } else if (explicitName != null) {
                val ext = fallbackName.substringAfterLast('.', "")
                if (ext.isNotEmpty()) "$explicitName.$ext" else explicitName
            } else {
                fallbackName
            }
            out += ExternalInitialSubtitle(
                displayName = displayName,
                uriOrPath = validated.playUriOrPath,
                contentUri = validated.contentUri,
                enabled = rawStr in enabledSet,
                isRemoteHttp = validated.isRemoteHttp,
            )
        }
        return out
    }

    private fun parseExternalAudios(
        context: Context,
        extras: Bundle,
        privatePrefixes: List<String>,
        packageName: String,
    ): List<ExternalInitialAudio> {
        val rawUris = mutableListOf<Uri>()
        rawUris += readUriList(extras, "audios")
        readSingleUri(extras, "audio")?.let { rawUris += it }
        readSingleUri(extras, "audio_uri")?.let { rawUris += it }
        if (rawUris.isEmpty()) return emptyList()

        val names = readStringArray(extras, "audios.name")
        val out = ArrayList<ExternalInitialAudio>(minOf(rawUris.size, MAX_EXTERNAL_AUDIO_ITEMS))
        val seen = HashSet<String>()
        for ((idx, uri) in rawUris.withIndex()) {
            if (out.size >= MAX_EXTERNAL_AUDIO_ITEMS) break
            val rawStr = uri.toString()
            if (!seen.add(rawStr)) continue
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val displayName = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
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
        extras: Bundle,
        privatePrefixes: List<String>,
        packageName: String,
        stagingDir: File,
    ): List<ExternalMediaAttachment> {
        val uris = listOfNotNull(
            readSingleUri(extras, "danmaku"),
            readSingleUri(extras, "danmaku_url"),
            readSingleUri(extras, "danmaku_uri"),
        ).distinctBy { it.toString() }
        if (uris.isEmpty()) return emptyList()

        val out = ArrayList<ExternalMediaAttachment>(uris.size)
        for ((idx, uri) in uris.withIndex()) {
            val validated = validateAuxiliaryUri(context, uri, privatePrefixes, packageName) ?: continue
            val name = validated.fallbackName.ifBlank { "external_danmaku_${idx + 1}.xml" }
            val fmtHint = name.substringAfterLast('.', "").lowercase()
            if (validated.isRemoteHttp) {
                // 远程弹幕严禁带内嵌 userInfo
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
        privatePrefixes: List<String>,
        packageName: String,
        mainPlayUrl: String,
        mainContentUri: String?,
        mainTitle: String,
        mainKey: String,
        mainMetadataBag: PlaybackMetadataBag?,
    ): PlaybackQueue? {
        if (extras == null) return null
        val rawUris = readUriList(extras, "video_list")
        if (rawUris.size <= 1) return null

        val names = readStringArray(extras, "video_list.name")
        val fileNames = readStringArray(extras, "video_list.filename")

        val items = ArrayList<PlayableMedia>(minOf(rawUris.size, MAX_EXTERNAL_VIDEO_LIST_ITEMS))
        var matchedIndex = -1

        for ((idx, uri) in rawUris.withIndex()) {
            if (items.size >= MAX_EXTERNAL_VIDEO_LIST_ITEMS) break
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
                if (uri.host.isNullOrBlank()) return null
                // 统一拦截全部附属 HTTP(S) 资源（subs / audios / danmaku / video_list）中的内嵌 userInfo 凭据
                if (!uri.encodedUserInfo.isNullOrEmpty()) return null
                val raw = uri.toString()
                val decodedSeg = uri.lastPathSegment?.let(::decodeUrlComponentPreservingPlus).orEmpty()
                ValidatedAuxiliaryUri(playUriOrPath = raw, contentUri = null, fallbackName = decodedSeg, isRemoteHttp = true)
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
        File(File(context.cacheDir, "ext_launch_staging"), UUID.randomUUID().toString())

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
            if (ms >= 0L) return ms
        }
        return null
    }

    internal fun parseCallerHeaders(extras: Bundle?): Map<String, String> {
        if (extras == null) return emptyMap()
        val combined = LinkedHashMap<String, String>()
        // MX Player 标准：`headers` String[] 键值交替
        val mxArray = runCatching { extras.getStringArray("headers") }.getOrNull()
        if (mxArray != null && mxArray.size >= 2) {
            var i = 0
            while (i + 1 < mxArray.size) {
                combined[mxArray[i]] = mxArray[i + 1]
                i += 2
            }
        }
        // VLC / 部分第三方客户端：`http_headers` / `headers` 为 Bundle 或 Map 或 String[]
        for (key in listOf("http_headers", "headers")) {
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
                    val strArr = raw.filterIsInstance<String>().toTypedArray()
                    if (strArr.size >= 2) {
                        var i = 0
                        while (i + 1 < strArr.size) {
                            combined[strArr[i]] = strArr[i + 1]
                            i += 2
                        }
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

    private fun <T : Parcelable> readParcelableExtra(intent: Intent, key: String, clazz: Class<T>): T? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, clazz)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(key)
            }
        }.getOrNull()

    private val POSITION_EXTRA_KEYS = listOf("position", "start_position", "seek")
    private val ALLOWED_SHARED_TEXT_SCHEMES = setOf("http", "https", "smb", "webdav", "webdavs", "dav", "davs")
    private val SHARED_NETWORK_URL_REGEX = Regex("""(?i)\b(?:https?|smb|webdavs?|davs?)://[^\s<>"']+""")
    private val VALID_EXTERNAL_ID_REGEX = Regex("""^[A-Za-z0-9._:-]{1,64}$""")
}
