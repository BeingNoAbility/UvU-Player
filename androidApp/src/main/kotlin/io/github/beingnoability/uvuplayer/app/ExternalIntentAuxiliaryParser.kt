package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.Process
import android.provider.OpenableColumns
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.media.DirectNetworkUriParser
import io.github.beingnoability.uvuplayer.core.media.EphemeralDirectSource
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialAudio
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialSubtitle
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.withPlaybackQueue
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

private const val MAX_EXTERNAL_DANMAKU_STAGE_BYTES = 16L * 1024L * 1024L
private const val MAX_EXTERNAL_VIDEO_LIST_ITEMS = 500
private const val MAX_EXTERNAL_SUB_ITEMS = 16
private const val MAX_EXTERNAL_AUDIO_ITEMS = 8
private const val MAX_EXTERNAL_DANMAKU_ITEMS = 3
private const val MAX_CLIPDATA_SCAN_ITEMS = 500
private const val MAX_DIAG_EXTRA_KEYS = 24

internal data class ClipResourceBuckets(
    val subtitles: List<Uri> = emptyList(),
    val audios: List<Uri> = emptyList(),
    val danmaku: List<Uri> = emptyList(),
    val videos: List<Uri> = emptyList(),
    val totalItemCount: Int = 0,
)

internal data class ExternalIntentDiagSnapshot(
    val action: String?,
    val scheme: String?,
    val extraKeys: Collection<String>,
    val videoListCount: Int,
    val playlistCount: Int,
    val clipVideoCount: Int,
    val clipTotalCount: Int,
    val resolvedQueueSize: Int,
)

internal enum class ExternalQueueSource { VIDEO_LIST, PLAYLIST, ANDROID_PLAYLIST, CLIP_DATA }

internal data class ResolvedQueueCandidate(
    val media: PlayableMedia,
    val isMain: Boolean,
    val displayName: String?,
    val fileName: String?,
)

internal data class ParsedAuxiliaryResources(
    val subtitles: List<ExternalInitialSubtitle>,
    val audios: List<ExternalInitialAudio>,
    val attachments: List<ExternalMediaAttachment>,
)

internal data class ExternalParseContext(
    val context: Context,
    val extras: Bundle?,
    val clipBuckets: ClipResourceBuckets,
    val privatePrefixes: List<String>,
    val packageName: String,
    val explicitStartPositionMs: Long?,
    val returnResult: Boolean,
    val metadataBag: PlaybackMetadataBag?,
)

internal data class ExternalMainTarget(
    val playUrl: String,
    val sanitizedOriginUrl: String,
    val contentUri: String?,
    val title: String,
    val headers: Map<String, String>,
    val ephemeralDirect: EphemeralDirectSource?,
)

internal data class ExternalVideoQueueContext(
    val parseCtx: ExternalParseContext,
    val mainTarget: ExternalMainTarget,
    val mainKey: String,
    val launchSessionToken: String,
)

/**
 * 外部调用方 Intent 的辅助资源与安全 Bundle 解析模块：
 * 负责 `ClipData`/多选分桶、外挂字幕/音轨/弹幕暂存、`video_list` 队列校验与防恶意 Parcelable 安全读取。
 */
internal object ExternalIntentAuxiliaryParser {

    internal enum class ClipKind { VIDEO, SUBTITLE, AUDIO, DANMAKU, UNKNOWN }

    private data class ValidatedAuxiliaryUri(
        val playUriOrPath: String,
        val contentUri: String?,
        val fallbackName: String,
        val isRemoteHttp: Boolean,
    )

    fun collectClipAndMultiShareResources(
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
            totalItemCount = raw.size,
        )
    }

    fun parseAuxiliaryResources(
        parseCtx: ExternalParseContext,
        stagingDir: File,
    ): ParsedAuxiliaryResources = ParsedAuxiliaryResources(
        subtitles = parseExternalSubtitles(parseCtx),
        audios = parseExternalAudios(parseCtx),
        attachments = parseExternalDanmakuAttachments(parseCtx, stagingDir),
    )

    /** 纯 JVM 可测：将字幕展示名（`subs.name`）与真实字幕扩展名（`subs.filename` → URI 路径 → 白名单校验）彻底解耦。 */
    fun resolveSubtitleDisplayNameAndExtension(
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

    fun defaultCanReadContentUri(context: Context, uri: Uri): Boolean = runCatching {
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** 纯 JVM 可测：将原始外部队列条目字符串按裸 POSIX 绝对路径（保真 `#`/`?`）或标准 URI 工厂解析。 */
    fun <U> parseRawQueueUriStringWith(raw: String, fromFile: (File) -> U?, fromUriString: (String) -> U?): U? {
        val trimmed = raw.trim().ifEmpty { return null }
        return if (trimmed.startsWith('/')) {
            runCatching { fromFile(File(trimmed)) }.getOrNull()
        } else {
            runCatching { fromUriString(trimmed) }.getOrNull()
        }
    }

    /** 将队列/外挂条目字符串转为 `Uri`：裸 `/` 绝对路径改走 `Uri.fromFile` 避免 `#`/`?` 被截断。 */
    fun parseRawQueueUriString(raw: String): Uri? =
        parseRawQueueUriStringWith(raw, fromFile = { Uri.fromFile(it) }, fromUriString = { it.toUri() })

    /** 纯 JVM 可测：规范化比对外部媒体 URI/本地路径（统一 `%XX` 十六进制大小写与主存储别名，严格保留 `?query`）。 */
    fun isSameExternalMediaUri(
        candUrl: String,
        candContentUri: String?,
        mainUrl: String,
        mainContentUri: String?,
    ): Boolean {
        if (mainContentUri != null && candContentUri != null &&
            (candContentUri == mainContentUri || normalizeExternalMediaUri(candContentUri) == normalizeExternalMediaUri(mainContentUri))
        ) {
            return true
        }
        return candUrl == mainUrl || normalizeExternalMediaUri(candUrl) == normalizeExternalMediaUri(mainUrl)
    }

    /** 纯 JVM 可测：零 I/O 判定队列 `content://` 条目是否允许入列（主 URI 恒放行；ClipData 豁免；extras 须已授权）。 */
    fun <U> shouldAllowQueueContentUri(
        rawUriString: String,
        uri: U,
        fromExtras: Boolean,
        mainUrl: String,
        mainContentUri: String?,
        isSelfOwned: (U) -> Boolean,
        canRead: (U) -> Boolean,
    ): Boolean {
        if (isSelfOwned(uri)) return false
        if (isSameExternalMediaUri(rawUriString, rawUriString, mainUrl, mainContentUri)) return true
        return !fromExtras || canRead(uri)
    }

    /** 纯 JVM 可测：生成脱敏诊断摘要，仅含 action、scheme、白名单字符净化后的排序 extra 键名与整型计数。 */
    fun formatExternalIntentDiagSummary(snapshot: ExternalIntentDiagSnapshot): String {
        val safeAction = sanitizeDiagToken(snapshot.action, maxLen = 64) ?: "none"
        val safeScheme = sanitizeDiagToken(snapshot.scheme?.lowercase(), maxLen = 24) ?: "none"
        val sortedKeys = snapshot.extraKeys.mapNotNull { sanitizeDiagToken(it, maxLen = 48) }.distinct().sorted()
        val keysText = if (sortedKeys.size > MAX_DIAG_EXTRA_KEYS) {
            sortedKeys.take(MAX_DIAG_EXTRA_KEYS).joinToString(",") + ",+${sortedKeys.size - MAX_DIAG_EXTRA_KEYS}more"
        } else {
            sortedKeys.joinToString(",")
        }
        return "action=$safeAction scheme=$safeScheme extras=[$keysText] " +
            "counts(video_list=${snapshot.videoListCount}, playlist=${snapshot.playlistCount}, " +
            "clip_video=${snapshot.clipVideoCount}, clip_total=${snapshot.clipTotalCount}, " +
            "resolved_queue=${snapshot.resolvedQueueSize})"
    }

    fun countExternalQueueExtras(extras: Bundle?): Pair<Int, Int> {
        if (extras == null) return 0 to 0
        val videoListCount = readUriList(extras, "video_list").size
        val playlistCount = readUriList(extras, "playlist").size + readUriList(extras, "android.intent.extra.PLAYLIST").size
        return videoListCount to playlistCount
    }

    fun parseVideoListQueue(
        queueCtx: ExternalVideoQueueContext,
        canReadContentUri: (Context, Uri) -> Boolean = ::defaultCanReadContentUri,
    ): PlaybackQueue? {
        val parseCtx = queueCtx.parseCtx
        val extras = parseCtx.extras
        val main = queueCtx.mainTarget
        val videoList = if (extras != null) readUriList(extras, "video_list") else emptyList()
        val playlist = if (extras != null) readUriList(extras, "playlist") else emptyList()
        val androidPlaylist = if (extras != null) readUriList(extras, "android.intent.extra.PLAYLIST") else emptyList()
        val sources = listOf(
            ExternalQueueSource.VIDEO_LIST to videoList,
            ExternalQueueSource.PLAYLIST to playlist,
            ExternalQueueSource.ANDROID_PLAYLIST to androidPlaylist,
            ExternalQueueSource.CLIP_DATA to parseCtx.clipBuckets.videos,
        )
        if (sources.all { it.second.size <= 1 }) return null

        val names = if (extras != null && videoList.size > 1) readStringArray(extras, "video_list.name") else emptyList()
        val fileNames = if (extras != null && videoList.size > 1) readStringArray(extras, "video_list.filename") else emptyList()
        val videoListIndex = if (extras != null && videoList.size > 1) readIntExtra(extras, "video_list.index") else null
        val mainMedia = PlayableMedia(
            url = main.playUrl,
            title = main.title,
            sourceKind = MediaSourceKind.EXTERNAL,
            providerId = ExternalMediaSourceProvider.PROVIDER_ID,
            contentUri = main.contentUri,
            mediaKey = queueCtx.mainKey,
            metadataBag = parseCtx.metadataBag,
        )
        return buildValidatedExternalQueue(sources, mainMedia, main.sanitizedOriginUrl, videoListIndex) { source, uri, rawIdx, allowMatch ->
            val labelOverride = if (source == ExternalQueueSource.VIDEO_LIST) {
                names.getOrNull(rawIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: fileNames.getOrNull(rawIdx)?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            resolveQueueItem(queueCtx, uri, rawIdx, labelOverride, allowMatch, source != ExternalQueueSource.CLIP_DATA, canReadContentUri)
        }
    }

    /** 纯 JVM 可测：按优先级筛选外部队列源、保留过滤索引映射并以安全文件名校验兜底 `video_list.index`。 */
    fun <T> buildValidatedExternalQueue(
        sources: List<Pair<ExternalQueueSource, List<T>>>,
        mainMedia: PlayableMedia,
        mainOriginUrl: String,
        videoListIndex: Int?,
        resolveCandidate: (ExternalQueueSource, T, Int, Boolean) -> ResolvedQueueCandidate?,
    ): PlaybackQueue? {
        for ((source, rawItems) in sources) {
            if (rawItems.size <= 1) continue
            val cap = minOf(rawItems.size, MAX_EXTERNAL_VIDEO_LIST_ITEMS)
            val items = ArrayList<PlayableMedia>(cap)
            val resolvedMeta = ArrayList<ResolvedQueueCandidate>(cap)
            val rawToFiltered = HashMap<Int, Int>(cap)
            var matchedIndex = -1

            for ((rawIdx, rawItem) in rawItems.withIndex()) {
                if (items.size >= MAX_EXTERNAL_VIDEO_LIST_ITEMS) break
                val resolved = resolveCandidate(source, rawItem, rawIdx, matchedIndex < 0) ?: continue
                val filteredIdx = items.size
                rawToFiltered[rawIdx] = filteredIdx
                if (resolved.isMain) matchedIndex = filteredIdx
                items += resolved.media
                resolvedMeta += resolved
            }
            if (items.size <= 1) continue

            if (matchedIndex < 0 && source == ExternalQueueSource.VIDEO_LIST && videoListIndex != null) {
                val mappedIdx = rawToFiltered[videoListIndex]
                if (mappedIdx != null) {
                    val meta = resolvedMeta[mappedIdx]
                    if (matchesMainFileName(mainMedia.title, mainOriginUrl, meta.displayName, meta.fileName)) {
                        matchedIndex = mappedIdx
                        items[mappedIdx] = mainMedia.copy(title = mainMedia.title.ifBlank { items[mappedIdx].title })
                    }
                }
            }
            if (matchedIndex < 0) {
                items.add(0, mainMedia)
                matchedIndex = 0
            }
            return items[matchedIndex].withPlaybackQueue(items, matchedIndex, maxItems = MAX_EXTERNAL_VIDEO_LIST_ITEMS).playbackQueue
        }
        return null
    }

    fun matchesMainFileName(mainTitle: String, mainOriginUrl: String, itemDisplayName: String?, itemFileName: String?): Boolean {
        val mainNames = buildSet {
            mainTitle.trim().takeIf { it.isNotEmpty() && !it.equals("Video", ignoreCase = true) }?.let { add(it.lowercase()) }
            if (!mainOriginUrl.startsWith("content://", ignoreCase = true)) {
                extractComparableFileName(mainOriginUrl).takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
            }
        }
        if (mainNames.isEmpty()) return false
        val candNames = buildSet {
            itemDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
            itemFileName?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
        }
        return candNames.any { it in mainNames }
    }

    fun buildExternalHttpOrLocalMediaKey(
        playUrl: String,
        sanitizedUrl: String,
        contentUri: String?,
    ): String {
        if (!contentUri.isNullOrBlank()) return MediaKeys.external(contentUri)
        val rawQuery = playUrl.substringAfter('?', "").substringBefore('#')
        if (rawQuery.isEmpty() || (!playUrl.startsWith("http://", ignoreCase = true) && !playUrl.startsWith("https://", ignoreCase = true))) {
            return MediaKeys.external(sanitizedUrl)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawQuery.toByteArray(Charsets.UTF_8))
        val shortHex = digest.take(4).joinToString("") { "%02x".format(it) }
        return MediaKeys.external("$sanitizedUrl#$shortHex")
    }

    fun extractClipDataUris(intent: Intent): List<Uri> {
        val clip = runCatching { intent.clipData }.getOrNull() ?: return emptyList()
        val count = minOf(clip.itemCount, MAX_CLIPDATA_SCAN_ITEMS)
        if (count <= 0) return emptyList()
        val out = ArrayList<Uri>(count)
        for (i in 0 until count) {
            runCatching { clip.getItemAt(i)?.uri }.getOrNull()?.let { out += it }
        }
        return out
    }

    fun classifyClipResource(context: Context, uri: Uri): ClipKind {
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

    fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else ""
        } ?: ""
    }.getOrDefault("")

    fun readBooleanExtra(extras: Bundle?, key: String): Boolean {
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

    fun readStringExtra(extras: Bundle?, key: String): String? {
        if (extras == null || !extras.containsKey(key)) return null
        return runCatching { extras.getString(key) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun readStringOrNumberExtra(extras: Bundle, key: String): String? {
        if (!extras.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return when (val v = runCatching { extras.get(key) }.getOrNull()) {
            is String -> v
            is Int, is Long -> v.toString()
            else -> null
        }
    }

    fun readIntExtra(extras: Bundle, key: String): Int? {
        if (!extras.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return when (val v = runCatching { extras.get(key) }.getOrNull()) {
            is Int -> v
            is Long -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    fun readParcelableUriList(intent: Intent, key: String): List<Uri> =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
            }
        }.getOrDefault(emptyList())

    fun <T : Parcelable> readParcelableExtra(intent: Intent, key: String, clazz: Class<T>): T? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, clazz)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(key)
            }
        }.getOrNull()

    private fun parseExternalSubtitles(parseCtx: ExternalParseContext): List<ExternalInitialSubtitle> {
        val extras = parseCtx.extras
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
        rawUris += parseCtx.clipBuckets.subtitles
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
            val validated = validateAuxiliaryUri(parseCtx, uri) ?: continue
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

    private fun parseExternalAudios(parseCtx: ExternalParseContext): List<ExternalInitialAudio> {
        val extras = parseCtx.extras
        val rawUris = mutableListOf<Uri>()
        if (extras != null) {
            rawUris += readUriList(extras, "audios")
            rawUris += readUriList(extras, "audio_tracks")
            readSingleUri(extras, "audio")?.let { rawUris += it }
            readSingleUri(extras, "audio_uri")?.let { rawUris += it }
        }
        rawUris += parseCtx.clipBuckets.audios
        if (rawUris.isEmpty()) return emptyList()

        val names = if (extras != null) readStringArray(extras, "audios.name") else emptyList()
        val fileNames = if (extras != null) readStringArray(extras, "audios.filename") else emptyList()
        val out = ArrayList<ExternalInitialAudio>(minOf(rawUris.size, MAX_EXTERNAL_AUDIO_ITEMS))
        val seen = HashSet<String>()
        for ((idx, uri) in rawUris.withIndex()) {
            if (out.size >= MAX_EXTERNAL_AUDIO_ITEMS) break
            val rawStr = uri.toString()
            if (!seen.add(rawStr)) continue
            val validated = validateAuxiliaryUri(parseCtx, uri) ?: continue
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
        parseCtx: ExternalParseContext,
        stagingDir: File,
    ): List<ExternalMediaAttachment> {
        val extras = parseCtx.extras
        val uris = buildList {
            if (extras != null) {
                readSingleUri(extras, "danmaku")?.let(::add)
                readSingleUri(extras, "danmaku_url")?.let(::add)
                readSingleUri(extras, "danmaku_uri")?.let(::add)
            }
            addAll(parseCtx.clipBuckets.danmaku)
        }.distinctBy { it.toString() }.take(MAX_EXTERNAL_DANMAKU_ITEMS)
        if (uris.isEmpty()) return emptyList()

        val out = ArrayList<ExternalMediaAttachment>(uris.size)
        for ((idx, uri) in uris.withIndex()) {
            val validated = validateAuxiliaryUri(parseCtx, uri) ?: continue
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
                    context = parseCtx.context,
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

    private fun resolveQueueItem(
        queueCtx: ExternalVideoQueueContext,
        uri: Uri,
        index: Int,
        labelOverride: String?,
        allowMatchMain: Boolean,
        fromExtras: Boolean,
        canReadContentUri: (Context, Uri) -> Boolean,
    ): ResolvedQueueCandidate? {
        val main = queueCtx.mainTarget
        val parseCtx = queueCtx.parseCtx
        // 仅当主会话本身为 Ephemeral SMB/WebDAV 时，放行严格同源同共享/同目录且无冲突凭据的队列项
        val ephemeralItem = validateSameOriginEphemeralQueueUri(
            uri = uri,
            ephemeralDirect = main.ephemeralDirect,
            launchSessionToken = queueCtx.launchSessionToken,
        )
        if (ephemeralItem != null) {
            val (itemPlayUrl, itemKey, fallbackName) = ephemeralItem
            val itemTitle = labelOverride ?: fallbackName.ifBlank { "Episode ${index + 1}" }
            val isMain = allowMatchMain && isSameExternalMediaUri(itemPlayUrl, null, main.playUrl, main.contentUri)
            val media = PlayableMedia(
                url = itemPlayUrl,
                title = if (isMain && main.title.isNotBlank()) main.title else itemTitle,
                sourceKind = MediaSourceKind.EXTERNAL,
                providerId = ExternalMediaSourceProvider.PROVIDER_ID,
                contentUri = null,
                mediaKey = if (isMain) queueCtx.mainKey else itemKey,
                metadataBag = if (isMain) parseCtx.metadataBag else null,
            )
            return ResolvedQueueCandidate(media, isMain, labelOverride, fallbackName.takeIf { it.isNotBlank() })
        }

        if (uri.scheme.equals("content", ignoreCase = true)) {
            val allowed = shouldAllowQueueContentUri(
                rawUriString = uri.toString(),
                uri = uri,
                fromExtras = fromExtras,
                mainUrl = main.playUrl,
                mainContentUri = main.contentUri,
                isSelfOwned = { ExternalUriSecurityPolicy.isSelfOwnedContentUri(parseCtx.context, it) },
                canRead = { canReadContentUri(parseCtx.context, it) },
            )
            if (!allowed) return null
        }

        val validated = validateAuxiliaryUri(parseCtx, uri) ?: return null
        val itemTitle = labelOverride ?: validated.fallbackName.ifBlank { "Episode ${index + 1}" }
        val cleanItemUrl = if (validated.isRemoteHttp) ExternalUriSecurityPolicy.stripUrlSecrets(validated.playUriOrPath) else validated.playUriOrPath
        val isMain = allowMatchMain && isSameExternalMediaUri(validated.playUriOrPath, validated.contentUri, main.playUrl, main.contentUri)
        val media = PlayableMedia(
            url = validated.playUriOrPath,
            title = if (isMain && main.title.isNotBlank()) main.title else itemTitle,
            sourceKind = MediaSourceKind.EXTERNAL,
            providerId = ExternalMediaSourceProvider.PROVIDER_ID,
            contentUri = validated.contentUri,
            mediaKey = if (isMain) queueCtx.mainKey else buildExternalHttpOrLocalMediaKey(validated.playUriOrPath, cleanItemUrl, validated.contentUri),
            metadataBag = if (isMain) parseCtx.metadataBag else null,
        )
        return ResolvedQueueCandidate(media, isMain, labelOverride, validated.fallbackName.takeIf { it.isNotBlank() })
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

    private fun validateAuxiliaryUri(
        parseCtx: ExternalParseContext,
        uri: Uri,
    ): ValidatedAuxiliaryUri? {
        val context = parseCtx.context
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (scheme) {
            "content" -> {
                if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return null
                val raw = uri.toString()
                val name = resolveDisplayName(context, uri).ifBlank { uri.lastPathSegment.orEmpty() }
                ValidatedAuxiliaryUri(playUriOrPath = raw, contentUri = raw, fallbackName = name, isRemoteHttp = false)
            }
            "file" -> {
                val canonical = ExternalUriSecurityPolicy.validateLocalFilePath(uri.path, parseCtx.packageName, parseCtx.privatePrefixes) ?: return null
                ValidatedAuxiliaryUri(canonical.path, null, canonical.name, isRemoteHttp = false)
            }
            "http", "https" -> {
                // 统一走 DirectNetworkUriParser 定向编码器（兼容未编码 `[` `]` / 空格 / Unicode，仍严拒内嵌 userInfo 与路径穿越）
                val (sanitizedUrl, fileName) = DirectNetworkUriParser.sanitizeAuxiliaryHttpUrl(uri.toString()) ?: return null
                ValidatedAuxiliaryUri(sanitizedUrl, null, fileName, isRemoteHttp = true)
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
            contentUri != null -> context.contentResolver.openInputStream(contentUri.toUri()) ?: return null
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
            is String -> parseRawQueueUriString(v)
            else -> null
        }
    }

    private fun readUriList(extras: Bundle, key: String): List<Uri> {
        if (!extras.containsKey(key)) return emptyList()
        val result = mutableListOf<Uri>()
        @Suppress("DEPRECATION")
        val raw = runCatching { extras.get(key) }.getOrNull() ?: return emptyList()
        when (raw) {
            is Array<*> -> appendParsedUris(raw.asIterable(), result)
            is List<*> -> appendParsedUris(raw, result)
            is Uri -> result += raw
            is String -> parseRawQueueUriString(raw)?.let { result += it }
        }
        return result
    }

    private fun appendParsedUris(items: Iterable<*>, out: MutableList<Uri>) {
        items.forEach { item ->
            when (item) {
                is Uri -> out += item
                is String -> parseRawQueueUriString(item)?.let(out::add)
            }
        }
    }

    private fun normalizeExternalMediaUri(raw: String): String {
        val trimmed = raw.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) {
            return LEGACY_SDCARD_PREFIX_REGEX.replaceFirst(trimmed, "/storage/emulated/0/")
        }
        val scheme = trimmed.substring(0, schemeIdx).lowercase()
        val qIdx = trimmed.indexOf('?', startIndex = schemeIdx + 3)
        val beforeQuery = if (qIdx >= 0) trimmed.substring(schemeIdx + 3, qIdx) else trimmed.substring(schemeIdx + 3)
        val queryAndFrag = if (qIdx >= 0) trimmed.substring(qIdx) else ""
        val normalizedBody = if ('%' in beforeQuery) PERCENT_HEX_REGEX.replace(beforeQuery) { it.value.uppercase() } else beforeQuery
        val rebuilt = "$scheme://$normalizedBody$queryAndFrag"
        return if (scheme == "file") LEGACY_FILE_SDCARD_PREFIX_REGEX.replaceFirst(rebuilt, "file:///storage/emulated/0/") else rebuilt
    }

    private fun extractComparableFileName(rawUrlOrPath: String): String =
        decodeUrlComponentPreservingPlus(rawUrlOrPath.substringBefore('?').substringBefore('#'))
            .substringAfterLast('/')
            .substringAfterLast(':')
            .trim()

    private fun sanitizeDiagToken(raw: String?, maxLen: Int): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return if (SAFE_DIAG_TOKEN_REGEX.matches(trimmed)) trimmed.take(maxLen) else "<redacted_key>"
    }

    private val PERCENT_HEX_REGEX = Regex("%[0-9a-fA-F]{2}")
    private val SAFE_DIAG_TOKEN_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val LEGACY_SDCARD_PREFIX_REGEX = Regex("^/sdcard/")
    private val LEGACY_FILE_SDCARD_PREFIX_REGEX = Regex("^file:///sdcard/", RegexOption.IGNORE_CASE)
    private val EXTERNAL_AUDIO_EXTENSIONS = setOf(
        "mka", "aac", "ac3", "eac3", "flac", "mp3", "opus", "ogg", "oga", "wav", "m4a", "dts", "thd", "wma",
    )
    private val SUBTITLE_MIME_TYPES = setOf(
        "application/x-subrip", "text/vtt", "text/x-ssa", "text/x-ass", "application/x-ass",
    )
}
