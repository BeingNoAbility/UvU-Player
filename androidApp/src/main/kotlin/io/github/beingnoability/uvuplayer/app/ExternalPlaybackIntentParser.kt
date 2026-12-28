package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.DirectNetworkUriParser
import io.github.beingnoability.uvuplayer.core.media.EphemeralDirectSource
import io.github.beingnoability.uvuplayer.core.media.ExternalHeaderSanitizer
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.ParsedDirectNetworkUri
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.extension.ExternalIdKeys
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackLocator
import io.github.beingnoability.uvuplayer.ui.player.PlayerLaunchRequest
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import java.io.File
import java.util.UUID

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
        logger: AppLogger? = null,
    ): ExternalIntentParseOutcome {
        if (intent == null) {
            return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")
        }
        return runSuspendCatching {
            parseUnsafe(context, intent, savedSmbConnections, savedWebDavConnections, logger)
        }.getOrElse {
            ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")
        }
    }

    private suspend fun parseUnsafe(
        context: Context,
        intent: Intent,
        savedSmbConnections: List<SmbConnection>?,
        savedWebDavConnections: List<WebDavConnection>?,
        logger: AppLogger?,
    ): ExternalIntentParseOutcome {
        val rawUri = extractMainUri(context, intent)
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")

        val scheme = rawUri.scheme?.lowercase()
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported or invalid playback link")

        val extras = runCatching { intent.extras }.getOrNull()
        val sanitizedHeaders = parseCallerHeaders(extras)
        val parseCtx = ExternalParseContext(
            context = context,
            extras = extras,
            clipBuckets = ExternalIntentAuxiliaryParser.collectClipAndMultiShareResources(context, intent, rawUri),
            privatePrefixes = ExternalUriSecurityPolicy.collectPrivateDirPrefixes(context),
            packageName = context.packageName,
            explicitStartPositionMs = parseExplicitStartPositionMs(extras),
            returnResult = ExternalIntentAuxiliaryParser.readBooleanExtra(extras, "return_result"),
            metadataBag = parseExternalMetadataBag(extras),
        )

        val outcome = when (scheme) {
            "content" -> parseContentUriOutcome(parseCtx, rawUri)
            "file" -> parseLocalFileOutcome(parseCtx, rawUri)
            "smb" -> parseSmbOutcome(parseCtx, rawUri, savedSmbConnections)
            "webdav", "webdavs", "dav", "davs", "http", "https" ->
                parseWebDavOrHttpOutcome(parseCtx, rawUri, sanitizedHeaders, savedWebDavConnections)
            else -> ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Unsupported playback protocol")
        }
        if (logger != null) {
            emitExternalIntentDiagLog(logger, intent, scheme, parseCtx, outcome)
        }
        return outcome
    }

    private fun emitExternalIntentDiagLog(
        logger: AppLogger,
        intent: Intent,
        scheme: String,
        parseCtx: ExternalParseContext,
        outcome: ExternalIntentParseOutcome,
    ) {
        val extraKeys = runCatching { parseCtx.extras?.keySet().orEmpty() }.getOrDefault(emptySet())
        val (videoListCount, playlistCount) = ExternalIntentAuxiliaryParser.countExternalQueueExtras(parseCtx.extras)
        val resolvedQueueSize = (outcome as? ExternalIntentParseOutcome.Ready)?.launch?.request?.queue?.items?.size ?: 0
        val summary = ExternalIntentAuxiliaryParser.formatExternalIntentDiagSummary(
            ExternalIntentDiagSnapshot(
                action = intent.action,
                scheme = scheme,
                extraKeys = extraKeys,
                videoListCount = videoListCount,
                playlistCount = playlistCount,
                clipVideoCount = parseCtx.clipBuckets.videos.size,
                clipTotalCount = parseCtx.clipBuckets.totalItemCount,
                resolvedQueueSize = resolvedQueueSize,
            ),
        )
        logger.appEvent("ExternalIntent", summary, LogLevel.INFO)
    }

    private fun parseContentUriOutcome(
        parseCtx: ExternalParseContext,
        rawUri: Uri,
    ): ExternalIntentParseOutcome {
        if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(parseCtx.context, rawUri)) {
            return ExternalIntentParseOutcome.Rejected(R.string.ext_err_blocked_uri, "Access to this URI is not allowed")
        }
        val rawStr = rawUri.toString()
        val title = resolveTitle(parseCtx.extras, parseCtx.context, rawUri, rawUri.lastPathSegment.orEmpty())
        return buildDirectExternalOutcome(
            parseCtx = parseCtx,
            stagingDir = createStagingDir(parseCtx.context),
            target = ExternalMainTarget(
                playUrl = rawStr,
                sanitizedOriginUrl = rawStr,
                contentUri = rawStr,
                title = title,
                headers = emptyMap(),
                ephemeralDirect = null,
            ),
        )
    }

    private fun parseLocalFileOutcome(
        parseCtx: ExternalParseContext,
        rawUri: Uri,
    ): ExternalIntentParseOutcome {
        val canonicalFile = ExternalUriSecurityPolicy.validateLocalFilePath(
            rawPath = rawUri.path,
            packageName = parseCtx.packageName,
            privateDirPrefixes = parseCtx.privatePrefixes,
        ) ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_blocked_uri, "Access to this file path is not allowed")
        val canonicalPath = canonicalFile.path
        val title = resolveTitle(parseCtx.extras, parseCtx.context, rawUri, canonicalFile.name)
        return buildDirectExternalOutcome(
            parseCtx = parseCtx,
            stagingDir = createStagingDir(parseCtx.context),
            target = ExternalMainTarget(
                playUrl = canonicalPath,
                sanitizedOriginUrl = canonicalPath,
                contentUri = null,
                title = title,
                headers = emptyMap(),
                ephemeralDirect = null,
            ),
        )
    }

    private suspend fun parseSmbOutcome(
        parseCtx: ExternalParseContext,
        rawUri: Uri,
        savedSmbConnections: List<SmbConnection>?,
    ): ExternalIntentParseOutcome {
        val parsed = DirectNetworkUriParser.parse(rawUri.toString()) as? ParsedDirectNetworkUri.Smb
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Invalid SMB playback link")
        val title = resolveTitle(parseCtx.extras, parseCtx.context, rawUri, parsed.fileName)
        val smbList = savedSmbConnections ?: runSuspendCatching {
            SmbConnectionRepositoryProvider.get(parseCtx.context.applicationContext).loadAll()
        }.getOrDefault(emptyList())
        val matchedSaved = DirectNetworkUriParser.matchSavedSmbConnection(parsed, smbList)
        if (matchedSaved != null) {
            // 已保存源确认严格限单目标，绝不解析外部 video_list 静默提权访问同服务器其他路径
            val locatorUrl = SmbPlaybackLocator(matchedSaved.id, parsed.relativePath).toUrl()
            val mediaKey = MediaKeys.smb(matchedSaved.id, parsed.relativePath)
            return ExternalIntentParseOutcome.NeedsSavedSourceConfirmation(
                pending = PendingSavedSourceConfirmation(
                    connectionName = matchedSaved.name,
                    sanitizedTargetPath = "/${parsed.share}/${parsed.relativePath}",
                    sourceKindLabel = "SMB",
                    returnResult = parseCtx.returnResult,
                    sanitizedOriginalUri = parsed.sanitizedUrl,
                    onConfirm = {
                        buildSavedSourceReadyLaunch(
                            parseCtx = parseCtx,
                            playUrl = locatorUrl,
                            sanitizedOriginalUri = parsed.sanitizedUrl,
                            title = title,
                            mediaKey = mediaKey,
                            sourceKind = MediaSourceKind.SMB,
                            providerId = "SMB",
                            headers = emptyMap(),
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
        return buildDirectExternalOutcome(
            parseCtx = parseCtx,
            stagingDir = createStagingDir(parseCtx.context),
            target = ExternalMainTarget(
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
            ),
        )
    }

    private suspend fun parseWebDavOrHttpOutcome(
        parseCtx: ExternalParseContext,
        rawUri: Uri,
        sanitizedHeaders: Map<String, String>,
        savedWebDavConnections: List<WebDavConnection>?,
    ): ExternalIntentParseOutcome {
        val parsed = DirectNetworkUriParser.parse(rawUri.toString()) as? ParsedDirectNetworkUri.WebDavOrHttpAuth
            ?: return ExternalIntentParseOutcome.Rejected(R.string.ext_err_invalid_uri, "Invalid network playback link")
        val title = resolveTitle(parseCtx.extras, parseCtx.context, rawUri, parsed.fileName)
        val callerHasAuthHeader = sanitizedHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }

        // 无内嵌凭据且调用方未自带 Authorization 头时，检测是否命中已保存 WebDAV 连接（命中必须显式确认防混淆代理人攻击）
        if (!parsed.hasInlineCredentials && !callerHasAuthHeader) {
            val webDavList = savedWebDavConnections ?: runSuspendCatching {
                WebDavConnectionRepositoryProvider.get(parseCtx.context.applicationContext).loadAll()
            }.getOrDefault(emptyList())
            val matchedSaved = DirectNetworkUriParser.matchSavedWebDavConnection(parsed, webDavList)
            if (matchedSaved != null) {
                // 已保存源确认严格限单目标，绝不解析外部 video_list 静默提权
                val mediaKey = MediaKeys.webDav(matchedSaved.id, parsed.sanitizedUrl)
                return ExternalIntentParseOutcome.NeedsSavedSourceConfirmation(
                    pending = PendingSavedSourceConfirmation(
                        connectionName = matchedSaved.name,
                        sanitizedTargetPath = parsed.normalizedPath,
                        sourceKindLabel = "WebDAV",
                        returnResult = parseCtx.returnResult,
                        sanitizedOriginalUri = parsed.sanitizedUrl,
                        onConfirm = {
                            buildSavedSourceReadyLaunch(
                                parseCtx = parseCtx,
                                playUrl = parsed.playbackUrl,
                                sanitizedOriginalUri = parsed.sanitizedUrl,
                                title = title,
                                mediaKey = mediaKey,
                                sourceKind = MediaSourceKind.WEBDAV,
                                providerId = "WEBDAV",
                                headers = sanitizedHeaders,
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
        // 当主链接为 Ephemeral WebDAV 时，严禁把内嵌 Authorization: Basic 混入 session.headers（仅允许经由 ephemeralWebDav 走父目录边界校验取出）
        val sessionHeaders = if (ephemeralWebDav != null) sanitizedHeaders else mergedHeaders
        return buildDirectExternalOutcome(
            parseCtx = parseCtx,
            stagingDir = createStagingDir(parseCtx.context),
            target = ExternalMainTarget(
                playUrl = parsed.playbackUrl,
                sanitizedOriginUrl = parsed.sanitizedUrl,
                contentUri = null,
                title = title,
                headers = sessionHeaders,
                ephemeralDirect = ephemeralWebDav,
            ),
        )
    }

    private fun buildSavedSourceReadyLaunch(
        parseCtx: ExternalParseContext,
        playUrl: String,
        sanitizedOriginalUri: String,
        title: String,
        mediaKey: String,
        sourceKind: MediaSourceKind,
        providerId: String,
        headers: Map<String, String>,
    ): ExternalParsedLaunchReady {
        val stagingDir = createStagingDir(parseCtx.context)
        val parsedAux = ExternalIntentAuxiliaryParser.parseAuxiliaryResources(parseCtx, stagingDir)
        val token = ExternalLaunchSessionRegistry.register(
            mainOriginUrl = playUrl,
            headers = headers,
            externalSubtitles = parsedAux.subtitles,
            externalAudioTracks = parsedAux.audios,
            externalAttachments = parsedAux.attachments,
            tempStagingDir = stagingDir.takeIf { it.exists() },
        )
        return ExternalParsedLaunchReady(
            request = PlayerLaunchRequest(
                rawUrl = playUrl,
                title = title,
                mediaKey = mediaKey,
                sourceKind = sourceKind,
                providerId = providerId,
                metadataBag = parseCtx.metadataBag,
                launchSessionToken = token,
                explicitStartPositionMs = parseCtx.explicitStartPositionMs,
                persistHistoryOverride = false,
            ),
            launchSessionToken = token,
            returnResult = parseCtx.returnResult,
            sanitizedOriginalUri = sanitizedOriginalUri,
        )
    }

    private fun buildDirectExternalOutcome(
        parseCtx: ExternalParseContext,
        stagingDir: File,
        target: ExternalMainTarget,
    ): ExternalIntentParseOutcome.Ready {
        val aux = ExternalIntentAuxiliaryParser.parseAuxiliaryResources(parseCtx, stagingDir)
        val token = ExternalLaunchSessionRegistry.register(
            mainOriginUrl = target.playUrl,
            headers = target.headers,
            externalSubtitles = aux.subtitles,
            externalAudioTracks = aux.audios,
            externalAttachments = aux.attachments,
            ephemeralDirectSource = target.ephemeralDirect,
            tempStagingDir = stagingDir.takeIf { it.exists() },
        )
        val mainKey = if (target.ephemeralDirect is EphemeralDirectSource.Smb) {
            ExternalLaunchSessionRegistry.buildEphemeralSmbMediaKey(token, target.sanitizedOriginUrl)
        } else {
            ExternalIntentAuxiliaryParser.buildExternalHttpOrLocalMediaKey(
                target.playUrl,
                target.sanitizedOriginUrl,
                target.contentUri,
            )
        }
        val queue = ExternalIntentAuxiliaryParser.parseVideoListQueue(
            ExternalVideoQueueContext(
                parseCtx = parseCtx,
                mainTarget = target,
                mainKey = mainKey,
                launchSessionToken = token,
            ),
        )
        return ExternalIntentParseOutcome.Ready(
            ExternalParsedLaunchReady(
                request = PlayerLaunchRequest(
                    rawUrl = target.playUrl,
                    title = target.title,
                    contentUri = target.contentUri,
                    mediaKey = mainKey,
                    sourceKind = MediaSourceKind.EXTERNAL,
                    providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                    metadataBag = parseCtx.metadataBag,
                    queue = queue,
                    launchSessionToken = token,
                    explicitStartPositionMs = parseCtx.explicitStartPositionMs,
                    persistHistoryOverride = false,
                ),
                launchSessionToken = token,
                returnResult = parseCtx.returnResult,
                sanitizedOriginalUri = target.sanitizedOriginUrl,
            ),
        )
    }

    internal fun extractMainUri(intent: Intent): Uri? = extractMainUri(context = null, intent = intent)

    internal fun extractMainUri(context: Context?, intent: Intent): Uri? = when (intent.action) {
        Intent.ACTION_VIEW -> intent.data ?: ExternalIntentAuxiliaryParser.extractClipDataUris(intent).firstOrNull()
        Intent.ACTION_SEND -> {
            val streamUri = ExternalIntentAuxiliaryParser.readParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            streamUri ?: ExternalIntentAuxiliaryParser.extractClipDataUris(intent).firstOrNull()
                ?: extractSharedUrlFromText(intent.getStringExtra(Intent.EXTRA_TEXT))
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val rawCandidates = (
                ExternalIntentAuxiliaryParser.readParcelableUriList(intent, Intent.EXTRA_STREAM) +
                    ExternalIntentAuxiliaryParser.extractClipDataUris(intent)
                ).distinctBy { it.toString() }
            val candidates = if (context != null) {
                rawCandidates.filterNot { ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, it) }
            } else {
                rawCandidates
            }
            if (candidates.isEmpty()) {
                null
            } else if (context != null) {
                // 多选分享视频 + 字幕时，优先挑首个视频条目作为主播放目标
                candidates.firstOrNull { uri ->
                    ExternalIntentAuxiliaryParser.classifyClipResource(context, uri) == ExternalIntentAuxiliaryParser.ClipKind.VIDEO
                } ?: candidates.first()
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
        extractSharedUrlString(rawText)?.let { runCatching { it.toUri() }.getOrNull() }

    internal fun resolveSubtitleDisplayNameAndExtension(
        explicitLabel: String?,
        explicitFileName: String?,
        fallbackName: String,
        index: Int,
    ): Pair<String, String?> = ExternalIntentAuxiliaryParser.resolveSubtitleDisplayNameAndExtension(
        explicitLabel = explicitLabel,
        explicitFileName = explicitFileName,
        fallbackName = fallbackName,
        index = index,
    )

    internal fun parseExplicitStartPositionMs(extras: Bundle?): Long? {
        if (extras == null) return null
        if (ExternalIntentAuxiliaryParser.readBooleanExtra(extras, "from_start")) return 0L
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
            ExternalIntentAuxiliaryParser.readStringExtra(extras, extraKey)?.let { combined[canonicalName] = it }
        }
        // 2. 标准头集合：android.media.intent.extra.HTTP_HEADERS / http_headers / headers（高优覆盖单键）
        for (key in HEADER_COLLECTION_KEYS) {
            if (!extras.containsKey(key)) continue
            @Suppress("DEPRECATION")
            val raw = runCatching { extras.get(key) }.getOrNull() ?: continue
            mergeHeaderCollectionRaw(raw, combined)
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
            val rawVal = ExternalIntentAuxiliaryParser.readStringOrNumberExtra(extras, extraKey)
                ?.trim()
                ?.take(MAX_EXTERNAL_ID_LEN)
                ?.takeIf { it.isNotEmpty() && VALID_EXTERNAL_ID_REGEX.matches(it) }
                ?: continue
            externalIds[ns] = rawVal
        }
        val seriesTitle = (
            ExternalIntentAuxiliaryParser.readStringExtra(extras, "series_title")
                ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, "show_title")
            )?.trim()?.take(MAX_METADATA_STRING_LEN)?.takeIf { it.isNotEmpty() }
        val episodeNumber = (
            ExternalIntentAuxiliaryParser.readIntExtra(extras, "episode")
                ?: ExternalIntentAuxiliaryParser.readIntExtra(extras, "episode_number")
            )?.takeIf { it in 1..10_000 }
        val episodeOffset = ExternalIntentAuxiliaryParser.readIntExtra(extras, "episode_offset")?.takeIf { it in -5_000..5_000 }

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
        val fromExtras = ExternalIntentAuxiliaryParser.readStringExtra(extras, "title")
            ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, Intent.EXTRA_TITLE)
            ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, "video_title")
            ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, "extra_title")
            ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, "name")
            ?: ExternalIntentAuxiliaryParser.readStringExtra(extras, "filename")
        if (!fromExtras.isNullOrBlank()) return fromExtras.trim().take(256)
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = ExternalIntentAuxiliaryParser.resolveDisplayName(context, uri)
            if (queried.isNotBlank()) return queried
        }
        val cleanFallback = decodeUrlComponentPreservingPlus(fallbackName.substringBefore('?').substringBefore('#'))
        return cleanFallback.ifBlank { "Video" }
    }

    private fun mergeHeaderCollectionRaw(raw: Any, combined: MutableMap<String, String>) {
        when (raw) {
            is Bundle -> raw.keySet().forEach { bk -> raw.getString(bk)?.let { combined[bk] = it } }
            is Map<*, *> -> raw.forEach { (mk, mv) ->
                val ks = mk as? String ?: return@forEach
                val vs = mv as? String ?: return@forEach
                combined[ks] = vs
            }
            is Array<*> -> mergeHeaderPairs(raw.filterIsInstance<String>(), combined)
            is List<*> -> mergeHeaderPairs(raw.filterIsInstance<String>(), combined)
        }
    }

    private fun mergeHeaderPairs(pairs: List<String>, combined: MutableMap<String, String>) {
        var i = 0
        while (i + 1 < pairs.size) {
            combined[pairs[i]] = pairs[i + 1]
            i += 2
        }
    }

    private fun createStagingDir(context: Context): File =
        File(File(context.cacheDir, ExternalLaunchSessionRegistry.STAGING_ROOT_DIR_NAME), UUID.randomUUID().toString())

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
    private val ALLOWED_SHARED_TEXT_SCHEMES = setOf("http", "https", "smb", "webdav", "webdavs", "dav", "davs")
    private val SHARED_NETWORK_URL_REGEX = Regex("""(?i)\b(?:https?|smb|webdavs?|davs?)://[^\s<>"']+""")
    private val VALID_EXTERNAL_ID_REGEX = Regex("""^[A-Za-z0-9._:-]{1,64}$""")
}
