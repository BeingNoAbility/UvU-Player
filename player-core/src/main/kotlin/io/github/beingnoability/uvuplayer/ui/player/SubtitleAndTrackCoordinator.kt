package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialSubtitle
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.copyExternalSubtitleTo
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.matchesTrackPattern
import io.github.beingnoability.uvuplayer.core.subtitle.SrtToAssConverter
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

private const val SIBLING_SUB_METADATA_WAIT_TIMEOUT_MS = 6_000L

private val FORCED_TRACK_REGEX = Regex("""(\bforced\b|强制|強製)""", RegexOption.IGNORE_CASE)
private val SIMPLIFIED_TRACK_REGEX = Regex(
    """(zh[-_]hans|zh[-_]cn|simplified|简体|简中|简日|简英|简双|\bchs\b|\bsc\b|\bgb\b)""",
    RegexOption.IGNORE_CASE,
)
private val TRADITIONAL_TRACK_REGEX = Regex(
    """(zh[-_]hant|zh[-_]tw|zh[-_]hk|traditional|繁体|繁體|繁中|繁日|繁英|\bcht\b|\btc\b|\bbig5\b)""",
    RegexOption.IGNORE_CASE,
)

internal fun isForcedSubtitleTrack(track: TrackInfo): Boolean =
    track.title?.let { FORCED_TRACK_REGEX.containsMatchIn(it) } == true

internal fun isExplicitSimplifiedTrack(track: TrackInfo): Boolean {
    val combined = "${track.title.orEmpty()} ${track.lang.orEmpty()}"
    return SIMPLIFIED_TRACK_REGEX.containsMatchIn(combined)
}

internal fun isExplicitTraditionalTrack(track: TrackInfo): Boolean {
    val combined = "${track.title.orEmpty()} ${track.lang.orEmpty()}"
    return TRADITIONAL_TRACK_REGEX.containsMatchIn(combined)
}

/**
 * 字幕首选轨两级匹配（用于解决 12 轨内封 PGS 等场景默认误选英文/繁体/Forced 轨）：
 * 1) 过滤出命中用户首选正则的轨道并优先排除 `forced`；
 * 2) 启用简体优先时：显式简体 > 非繁体通用中文(`zho`/`chi`) > 任意命中轨。
 */
internal fun pickPreferredSubtitleTrack(
    subtitles: List<TrackInfo>,
    pattern: String,
    preferSimplifiedChinese: Boolean,
): TrackInfo? {
    val matched = subtitles.filter { it.matchesTrackPattern(pattern) }
    if (matched.isEmpty()) return null
    val nonForced = matched.filterNot(::isForcedSubtitleTrack).ifEmpty { matched }
    if (preferSimplifiedChinese) {
        nonForced.firstOrNull(::isExplicitSimplifiedTrack)?.let { return it }
        nonForced.firstOrNull { !isExplicitTraditionalTrack(it) }?.let { return it }
    }
    return nonForced.first()
}

internal fun shouldAutoLoadSiblingSubtitle(
    embeddedSubtitles: List<TrackInfo>,
    settings: PlayerSessionSettings,
): Boolean {
    if (!settings.subtitle.autoLoadSiblingSubtitle) return false
    val pattern = settings.subtitle.defaultTrackPattern.trim()
    if (pattern.isEmpty()) return embeddedSubtitles.isEmpty()
    // 已有命中首选正则的非 forced 内封字幕时不再重复挂载同目录外挂字幕；
    // 若内封仅有英文字幕等非首选语言，仍自动扫描并挂载同目录中文 .ass/.srt/.sup。
    return embeddedSubtitles.none { it.matchesTrackPattern(pattern) && !isForcedSubtitleTrack(it) }
}

internal val SECONDARY_TEXT_SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")

/** 校验副字幕文件名（副字幕仅支持文本字幕 `.srt` / `.vtt` / `.ass` / `.ssa`）。 */
internal fun validateSecondarySubtitleFileName(
    displayName: String?,
    context: Context? = null,
): Result<String> {
    val trimmed = displayName?.trim().orEmpty()
    val ext = trimmed.substringAfterLast('.', "").lowercase()
    if (trimmed.isEmpty() || '.' !in trimmed || ext !in SECONDARY_TEXT_SUBTITLE_EXTENSIONS) {
        val fallback = "Secondary subtitles only support text formats (.srt / .vtt / .ass / .ssa)"
        val msg = context?.localizedStringOrFallback(R.string.player_err_sub_secondary_text_only, fallback) ?: fallback
        return Result.failure(IllegalArgumentException(msg))
    }
    return Result.success(ext)
}

/** 严格校验 SAF 外挂字幕扩展名（放宽 OpenDocument 全部文件过滤后严禁静默 fallback 为 ass）。 */
internal fun validateExternalSubtitleFileName(
    displayName: String?,
    context: Context? = null,
): Result<String> {
    val trimmed = displayName?.trim().orEmpty()
    val ext = trimmed.substringAfterLast('.', "").lowercase()
    if (trimmed.isEmpty() || '.' !in trimmed || ext.isEmpty()) {
        val fallback = "Unrecognized subtitle format. Choose an .ass / .ssa / .srt / .vtt / .sup file."
        val msg = context?.localizedStringOrFallback(R.string.player_err_sub_unrecognized_format, fallback) ?: fallback
        return Result.failure(IllegalArgumentException(msg))
    }
    if (ext == "idx" || ext == "sub") {
        val fallback = "VobSub (.idx / .sub) requires paired files in the same folder. Use \"Pick from Folder\" to load the .idx file."
        val msg = context?.localizedStringOrFallback(R.string.player_err_sub_vobsub_needs_folder, fallback) ?: fallback
        return Result.failure(IllegalArgumentException(msg))
    }
    if (ext !in SiblingSubtitleMatcher.extensions) {
        val fallback = "Unsupported subtitle format .$ext (only .ass / .ssa / .srt / .vtt / .sup supported)"
        val msg = context?.localizedStringOrFallback(R.string.player_err_sub_unsupported_format, fallback, ext) ?: fallback
        return Result.failure(IllegalArgumentException(msg))
    }
    return Result.success(ext)
}

/**
 * 字幕/音轨自动选轨（每集一次性门闩）、同目录外挂字幕加载与外部文件导入协作类。
 */
internal class SubtitleAndTrackCoordinator(
    private val appContext: Context,
    private val tempFileSession: PlaybackTempFileSession,
    private val siblingSubtitleLoader: SiblingSubtitleLoader,
) {
    private var autoAudioAppliedEpisodeGen: Long = -1L
    private var autoSubtitleAppliedEpisodeGen: Long = -1L
    private val episodeTempGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    private fun subTempPrefix(kind: String): String = "sub_g${episodeTempGeneration.get()}_$kind"

    fun resetEpisodeTrackSelectionLatch() {
        autoAudioAppliedEpisodeGen = -1L
        autoSubtitleAppliedEpisodeGen = -1L
    }

    fun markSubtitleAutoSelectionDone(episodeGeneration: Long) {
        autoSubtitleAppliedEpisodeGen = episodeGeneration
    }

    fun resolveDefaultTrackSelection(
        trackList: TrackList,
        settings: PlayerSessionSettings,
        userPickedAudio: Boolean,
        userPickedSubtitle: Boolean,
        autoAudioAlreadyApplied: Boolean = false,
        autoSubtitleAlreadyApplied: Boolean = false,
    ): Pair<Int?, Int?> {
        val audioPattern = settings.playback.defaultAudioTrackPattern.trim()
        val selectedAudioId = if (!userPickedAudio &&
            !autoAudioAlreadyApplied &&
            audioPattern.isNotEmpty() &&
            trackList.audio.size > 1
        ) {
            trackList.audio.firstOrNull { it.matchesTrackPattern(audioPattern) }
                ?.takeIf { !it.selected }
                ?.id
        } else {
            null
        }
        val subPattern = settings.subtitle.defaultTrackPattern.trim()
        val selectedSubId = if (!userPickedSubtitle &&
            !autoSubtitleAlreadyApplied &&
            subPattern.isNotEmpty() &&
            trackList.subtitle.isNotEmpty()
        ) {
            val preferSc = settings.subtitle.languagePreference.equals("sc", ignoreCase = true) ||
                subPattern == DEFAULT_SUBTITLE_TRACK_PATTERN
            pickPreferredSubtitleTrack(trackList.subtitle, subPattern, preferSc)
                ?.takeIf { !it.selected }
                ?.id
        } else {
            null
        }
        return selectedAudioId to selectedSubId
    }

    fun applyDefaultTrackSelectionIfNeeded(
        trackList: TrackList,
        settings: PlayerSessionSettings,
        preparedPresent: Boolean,
        episodeGeneration: Long,
        userPickedAudio: Boolean,
        userPickedSubtitle: Boolean,
        engine: PlaybackEngine,
    ) {
        if (!preparedPresent || episodeGeneration <= 0L) return
        val audioAlreadyDone = autoAudioAppliedEpisodeGen == episodeGeneration
        val subAlreadyDone = autoSubtitleAppliedEpisodeGen == episodeGeneration
        val (audioId, subId) = resolveDefaultTrackSelection(
            trackList = trackList,
            settings = settings,
            userPickedAudio = userPickedAudio,
            userPickedSubtitle = userPickedSubtitle,
            autoAudioAlreadyApplied = audioAlreadyDone,
            autoSubtitleAlreadyApplied = subAlreadyDone,
        )
        if (!audioAlreadyDone && trackList.audio.isNotEmpty()) {
            autoAudioAppliedEpisodeGen = episodeGeneration
            audioId?.let(engine::setAudioTrack)
        }
        if (!subAlreadyDone && trackList.subtitle.isNotEmpty()) {
            autoSubtitleAppliedEpisodeGen = episodeGeneration
            subId?.let(engine::setSubtitleTrack)
        }
    }

    fun applySubtitleStyleUpdates(
        previous: PlayerSessionSettings,
        effective: PlayerSessionSettings,
        engine: PlaybackEngine,
    ) {
        if (engine.needsInit()) return
        val nextConfig = effective.toSubtitleStyleConfig()
        if (previous.toSubtitleStyleConfig() != nextConfig) {
            engine.applySubtitleStyle(nextConfig)
        }
    }

    /**
     * 挂载外部调用方随 Intent 传入的外挂字幕（MX `subs`/`subs.enable`、VLC `subtitles_location` 等）：
     * - 文本字幕按同源规则下载/暂存至会话临时文件；`.sup` 大体积图形字幕走随机读流避免 32 位设备 OOM；
     * - 非默认选中项先挂、目标默认选中项（`subs.enable` 或首条）最后挂，确保全部外挂字幕可见且目标字幕立即生效。
     */
    suspend fun mountCallerExternalSubtitles(
        prepared: PreparedEpisodeInfo,
        episodeGeneration: Long,
        isRequestActive: () -> Boolean,
        engine: PlaybackEngine,
    ): Boolean {
        val session = ExternalLaunchSessionRegistry.get(prepared.launchSessionToken) ?: return false
        if (session.externalSubtitles.isEmpty()) return false
        if (!session.matchesMainItem(prepared.playUrl, prepared.contentUri)) return false

        val primaryIndex = session.externalSubtitles.indexOfFirst { it.enabled }.takeIf { it >= 0 } ?: 0
        val ordered = buildList(session.externalSubtitles.size) {
            session.externalSubtitles.forEachIndexed { idx, sub ->
                if (idx != primaryIndex) add(sub)
            }
            add(session.externalSubtitles[primaryIndex])
        }

        var mountedAny = false
        for (sub in ordered) {
            if (!isRequestActive()) return mountedAny
            val source = resolveCallerExternalSubtitleSource(sub, session, prepared.allowInsecureTls) ?: continue
            if (!isRequestActive()) return mountedAny
            engine.addExternalSubtitle(source)
            mountedAny = true
        }
        if (mountedAny) {
            markSubtitleAutoSelectionDone(episodeGeneration)
        }
        return mountedAny
    }

    private suspend fun resolveCallerExternalSubtitleSource(
        sub: ExternalInitialSubtitle,
        session: io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSession,
        mainAllowInsecureTls: Boolean,
    ): ExternalSubtitleSource? = withContext(Dispatchers.IO) {
        val ext = sub.displayName.substringAfterLast('.', "").lowercase()
        val isGraphics = ext == "sup" || ext == "idx"
        if (sub.isRemoteHttp) {
            val sameOrigin = ExternalUriSecurityPolicy.sameOriginSchemeHostPort(session.mainOriginUrl, sub.uriOrPath)
            val safeHeaders = if (sameOrigin) session.headersForUrl(sub.uriOrPath) else emptyMap()
            val redirectPolicy = if (safeHeaders.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW
            val allowInsecure = sameOrigin && mainAllowInsecureTls
            if (isGraphics) {
                val client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = sub.uriOrPath,
                    redirectPolicy = redirectPolicy,
                    allowInsecureTls = allowInsecure,
                    headers = safeHeaders,
                )
                return@withContext ExternalSubtitleSource(
                    displayName = sub.displayName,
                    byteSourceFactory = { HttpRangeByteSource(url = sub.uriOrPath, headers = safeHeaders, client = client) },
                )
            }
            val lease = tempFileSession.newFile(subTempPrefix("ext_http"), ext.ifEmpty { "srt" })
            return@withContext try {
                val client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = sub.uriOrPath,
                    redirectPolicy = redirectPolicy,
                    allowInsecureTls = allowInsecure,
                    headers = safeHeaders,
                ).newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .callTimeout(15, TimeUnit.SECONDS)
                    .build()
                val reqBuilder = okhttp3.Request.Builder().url(sub.uriOrPath)
                for ((k, v) in safeHeaders) reqBuilder.header(k, v)
                val maxBytes = maxExternalSubtitleBytesFor(sub.displayName)
                val call = client.newCall(reqBuilder.build())
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                val downloaded = try {
                    runSuspendCatching {
                        call.execute().use { resp ->
                            if (resp.code !in 200..299) return@use false
                            resp.body.byteStream().use { input ->
                                lease.file.outputStream().use { out -> input.copyExternalSubtitleTo(out, maxBytes) }
                            }
                            lease.file.length() > 0L
                        }
                    }.getOrDefault(false)
                } finally {
                    cancelHandle?.dispose()
                }
                if (downloaded) {
                    ExternalSubtitleSource(displayName = sub.displayName, localPath = lease.file.absolutePath)
                } else {
                    runCatching { lease.file.delete() }
                    null
                }
            } finally {
                lease.close()
            }
        }
        val contentUri = sub.contentUri?.takeIf { it.startsWith("content://", ignoreCase = true) }
        if (contentUri != null) {
            val parsedUri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return@withContext null
            if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsedUri)) return@withContext null
            if (isGraphics) {
                val readable = runCatching {
                    appContext.contentResolver.openAssetFileDescriptor(parsedUri, "r")?.use { true } == true
                }.getOrDefault(false)
                if (!readable) return@withContext null
                return@withContext ExternalSubtitleSource(
                    displayName = sub.displayName,
                    byteSourceFactory = {
                        val pfd = checkNotNull(appContext.contentResolver.openFileDescriptor(parsedUri, "r")) {
                            "Unable to open external SAF subtitle"
                        }
                        SafParcelFdByteSource(pfd, pfd.statSize)
                    },
                )
            }
            val lease = tempFileSession.newFile(subTempPrefix("ext_saf"), ext.ifEmpty { "srt" })
            return@withContext try {
                val maxBytes = maxExternalSubtitleBytesFor(sub.displayName)
                val ok = runSuspendCatching {
                    appContext.contentResolver.openInputStream(parsedUri)?.use { input ->
                        lease.file.outputStream().use { out -> input.copyExternalSubtitleTo(out, maxBytes) }
                    } != null && lease.file.length() > 0L
                }.getOrDefault(false)
                if (ok) {
                    ExternalSubtitleSource(displayName = sub.displayName, localPath = lease.file.absolutePath)
                } else {
                    runCatching { lease.file.delete() }
                    null
                }
            } finally {
                lease.close()
            }
        }
        val safeFile = ExternalUriSecurityPolicy.validateLocalFilePath(appContext, sub.uriOrPath)
            ?.takeIf { it.canRead() }
            ?: return@withContext null
        ExternalSubtitleSource(displayName = sub.displayName, localPath = safeFile.path)
    }

    suspend fun autoLoadSiblingSubtitleIfNeeded(
        prepared: PreparedEpisodeInfo,
        episodeGeneration: Long,
        settings: PlayerSessionSettings,
        isRequestActive: () -> Boolean,
        engine: PlaybackEngine,
    ) {
        if (!settings.subtitle.autoLoadSiblingSubtitle) return
        awaitMediaMetadataReady(
            stateFlow = engine.state,
            mediaInfoFlow = engine.mediaInfo,
            totalTimeoutMs = SIBLING_SUB_METADATA_WAIT_TIMEOUT_MS,
        )
        if (!isRequestActive() || engine.state.value.status == PlaybackStatus.ERROR) return
        delay(150)
        if (!isRequestActive() || !shouldAutoLoadSiblingSubtitle(engine.tracks.value.subtitle, settings)) return
        val candidates = withContext(Dispatchers.IO) {
            runSuspendCatching {
                siblingSubtitleLoader.listCandidates(
                    mediaKey = prepared.mediaKey,
                    contentUri = prepared.contentUri,
                    videoTitle = prepared.playTitle,
                    preference = settings.subtitle.languagePreference,
                    providerId = prepared.providerId,
                )
            }.getOrDefault(emptyList())
        }
        if (!isRequestActive() || !shouldAutoLoadSiblingSubtitle(engine.tracks.value.subtitle, settings)) return
        val first = candidates.firstOrNull() ?: return
        val source = buildExternalSubtitleSource(first) ?: return
        if (!isRequestActive()) return
        markSubtitleAutoSelectionDone(episodeGeneration)
        engine.addExternalSubtitle(source)
    }

    /**
     * 将同目录候选字幕构造为 [ExternalSubtitleSource]：
     * - 对 `.sup` 与 `.idx`（带伴随 `.sub`）直接透传零落盘随机读 [MediaByteSource]（避免 200 MiB 全量下载）；
     * - 对小型文本字幕（`.ass`/`.ssa`/`.srt`/`.vtt`）下载到会话临时文件。
     */
    suspend fun buildExternalSubtitleSource(picked: SiblingSubtitleLoader.Candidate): ExternalSubtitleSource? {
        val ext = picked.displayName.substringAfterLast('.', "").lowercase()
        if ((ext == "sup" || ext == "idx") && picked.byteSourceFactory != null) {
            return ExternalSubtitleSource(
                displayName = picked.displayName,
                byteSourceFactory = picked.byteSourceFactory,
                companionByteSourceFactory = picked.companionByteSourceFactory,
            )
        }
        val file = downloadSiblingSubtitle(picked) ?: return null
        return ExternalSubtitleSource(
            displayName = picked.displayName,
            localPath = file.absolutePath,
        )
    }

    suspend fun listAllSiblingSubtitles(prepared: PreparedEpisodeInfo): List<SiblingSubtitleLoader.Candidate> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                siblingSubtitleLoader.listAllSubtitles(
                    mediaKey = prepared.mediaKey,
                    contentUri = prepared.contentUri,
                    providerId = prepared.providerId,
                )
            }.getOrDefault(emptyList())
        }

    suspend fun downloadSiblingSubtitle(picked: SiblingSubtitleLoader.Candidate): File? =
        withContext(Dispatchers.IO) {
            val lease = tempFileSession.newFile("sub_auto", picked.displayName.substringAfterLast('.', "srt"))
            try {
                siblingSubtitleLoader.download(picked, lease.file)
            } finally {
                lease.close()
            }
        }

    suspend fun readFirstSiblingTextSubtitle(
        prepared: PreparedEpisodeInfo,
        preference: String,
        maxBytes: Long,
    ): ExtensionSubtitleText? = withContext(Dispatchers.IO) {
        val boundedMax = maxBytes.coerceIn(1_024L, 8L * 1024L * 1024L)
        val prioritized = runSuspendCatching {
            siblingSubtitleLoader.listCandidates(
                mediaKey = prepared.mediaKey,
                contentUri = prepared.contentUri,
                videoTitle = prepared.playTitle,
                preference = preference,
                providerId = prepared.providerId,
            )
        }.getOrDefault(emptyList())
        val fallback = if (prioritized.isEmpty()) listAllSiblingSubtitles(prepared) else emptyList()
        val textCandidate = (prioritized + fallback).firstOrNull { cand ->
            val ext = cand.displayName.substringAfterLast('.', "").lowercase()
            ext in SUPPORTED_GENERATED_SUBTITLE_FORMATS
        } ?: return@withContext null
        val file = downloadSiblingSubtitle(textCandidate) ?: return@withContext null
        if (!file.isFile || file.length() > boundedMax) return@withContext null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
        val ext = textCandidate.displayName.substringAfterLast('.', "srt").lowercase()
        val decoded = SrtToAssConverter.decodeTextBytes(bytes, textCandidate.displayName)
        ExtensionSubtitleText(
            displayName = textCandidate.displayName,
            format = ext,
            content = decoded,
        )
    }

    suspend fun writeGeneratedTextSubtitle(
        displayName: String,
        format: String,
        content: String,
    ): File? = withContext(Dispatchers.IO) {
        val ext = format.trim().trimStart('.').lowercase()
        if (ext !in SUPPORTED_GENERATED_SUBTITLE_FORMATS) return@withContext null
        val rawBytes = content.toByteArray(Charsets.UTF_8)
        if (rawBytes.isEmpty() || rawBytes.size > 8 * 1024 * 1024) return@withContext null
        val lease = tempFileSession.newFile(subTempPrefix("ext"), ext)
        var ok = false
        try {
            lease.file.writeBytes(rawBytes)
            ok = true
            lease.file
        } catch (_: Throwable) {
            null
        } finally {
            if (!ok) runCatching { lease.file.delete() }
            lease.close()
        }
    }

    suspend fun importExternalSubtitle(uri: Uri): Result<File> =
        importSubtitleWithValidator(uri, prefix = subTempPrefix("import")) { name ->
            validateExternalSubtitleFileName(name, appContext)
        }

    suspend fun importSecondarySubtitle(uri: Uri): Result<Pair<File, String>> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            val displayName = resolveSubtitleDisplayName(uri)
            val ext = validateSecondarySubtitleFileName(displayName, appContext).getOrThrow()
            val maxBytes = maxExternalSubtitleBytesFor(displayName ?: "sec.$ext")
            val lease = tempFileSession.newFile(subTempPrefix("sec"), ext)
            var ok = false
            try {
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    lease.file.outputStream().use { out -> input.copyExternalSubtitleTo(out, maxBytes) }
                } ?: error(
                    appContext.localizedStringOrFallback(
                        R.string.player_err_sub_read_failed,
                        "Unable to read subtitle file",
                    ),
                )
                ok = true
                lease.file to (displayName ?: lease.file.name)
            } finally {
                if (!ok) runCatching { lease.file.delete() }
                lease.close()
            }
        }
    }

    private suspend fun importSubtitleWithValidator(
        uri: Uri,
        prefix: String,
        validator: (String?) -> Result<String>,
    ): Result<File> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            val displayName = resolveSubtitleDisplayName(uri)
            val ext = validator(displayName).getOrThrow()
            val maxBytes = maxExternalSubtitleBytesFor(displayName ?: "import.$ext")
            val lease = tempFileSession.newFile(prefix, ext)
            var ok = false
            try {
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    lease.file.outputStream().use { out -> input.copyExternalSubtitleTo(out, maxBytes) }
                } ?: error(
                    appContext.localizedStringOrFallback(
                        R.string.player_err_sub_read_failed,
                        "Unable to read subtitle file",
                    ),
                )
                ok = true
                lease.file
            } finally {
                if (!ok) runCatching { lease.file.delete() }
                lease.close()
            }
        }
    }

    private fun resolveSubtitleDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) {
                    val name = cursor.getString(idx)?.trim()
                    if (!name.isNullOrEmpty()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    suspend fun importExtensionExternalFile(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            val displayName = resolveSubtitleDisplayName(uri)
            val safeExt = displayName
                ?.substringAfterLast('.', "")
                ?.lowercase()
                ?.filter(Char::isLetterOrDigit)
                ?.take(8)
                ?.takeIf { it.isNotEmpty() && '.' in displayName }
                ?: "bin"
            val lease = tempFileSession.newFile("ext_play", safeExt)
            var ok = false
            try {
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    lease.file.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_EXTENSION_EXTERNAL_FILE_BYTES) {
                                throw IllegalArgumentException(
                                    appContext.localizedStringOrFallback(
                                        R.string.player_err_ext_file_too_large,
                                        "External file exceeds the 16 MB limit",
                                    ),
                                )
                            }
                            out.write(buf, 0, n)
                        }
                    }
                } ?: error(
                    appContext.localizedStringOrFallback(
                        R.string.player_err_file_read_failed,
                        "Unable to read file",
                    ),
                )
                ok = true
                lease.file
            } finally {
                if (!ok) runCatching { lease.file.delete() }
                lease.close()
            }
        }
    }

    private companion object {
        const val MAX_EXTENSION_EXTERNAL_FILE_BYTES = 16L * 1024L * 1024L
        val SUPPORTED_GENERATED_SUBTITLE_FORMATS = setOf("srt", "vtt", "ass", "ssa")
    }

    fun clearEpisodeTempSubtitles() {
        val nextGen = episodeTempGeneration.incrementAndGet()
        tempFileSession.clearFilesWithPrefixAsync(prefix = "sub_", keepPrefix = "sub_g${nextGen}_")
    }

    fun closeTempFileSession() {
        tempFileSession.closeSession()
    }
}
