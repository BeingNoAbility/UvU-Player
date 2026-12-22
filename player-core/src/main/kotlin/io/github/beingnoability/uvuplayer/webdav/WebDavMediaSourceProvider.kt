package io.github.beingnoability.uvuplayer.webdav

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.StreamingPrefixHasher
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.formatBrowserSearchDepthLabel
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.ui.browser.AddWebDavConnectionDialog
import io.github.beingnoability.uvuplayer.ui.browser.WebDavBrowserScreen
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class WebDavMediaSourceProvider(
    private val repositoryProvider: (Context) -> WebDavConnectionRepository = WebDavConnectionRepositoryProvider::get,
    private val settingsStoreProvider: (Context) -> WebDavSettingsStore = WebDavSettingsStoreProvider::get,
    private val okHttpClientProvider: (url: String, allowInsecureTls: Boolean) -> OkHttpClient = AppHttpTlsRuntime::okHttpClientForOrigin,
) : MediaSourceProvider {

    override val providerId: String = "WEBDAV"
    override val displayName: String = "WebDAV"
    override val addChoices: List<AddSourceChoice> = listOf(
        AddSourceChoice(CHOICE_ADD_WEBDAV, "WebDAV Server"),
    )
    override val settingsCategoryTitle: String = "File Browsing"
    override val settingsCategorySubtitle: String = "Auto-enter season folders & cross-protocol search"
    override val settingsIcon: ImageVector get() = Icons.Rounded.Cloud
    override val defaultSourceKind: MediaSourceKind = MediaSourceKind.WEBDAV

    override fun resolveAddChoices(context: Context): List<AddSourceChoice> = listOf(
        AddSourceChoice(
            CHOICE_ADD_WEBDAV,
            context.localizedStringOrFallback(R.string.player_source_webdav_choice, "WebDAV Server"),
        ),
    )

    override fun resolveSettingsCategoryTitle(context: Context): String =
        context.localizedStringOrFallback(R.string.player_settings_browsing_title, settingsCategoryTitle)

    override fun resolveSettingsCategorySubtitle(context: Context): String =
        context.localizedStringOrFallback(R.string.player_settings_browsing_subtitle, settingsCategorySubtitle)

    override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean =
        mediaKey?.startsWith("webdav:") == true

    override fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: target.recordUrl.ifBlank { target.url }

    override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        ExtensionSourceKind.WEBDAV

    override fun resolveLogicalPath(target: PreparedPlaybackTarget): String {
        val rawPath = parseWebDavRecordPath(target.mediaKey.orEmpty())
            ?: runCatching { java.net.URI(target.recordUrl.ifBlank { target.url }).rawPath }.getOrNull()
            ?: return ""
        return decodeUrlComponentPreservingPlus(rawPath)
            .replace('\\', '/')
            .replace(Regex("/+"), "/")
            .trim('/')
    }

    override fun formatPlaybackError(rawError: String): Pair<String, String?>? =
        resolveWebDavPlaybackError(rawError) { _, fallback -> fallback }

    override fun formatPlaybackError(context: Context, rawError: String): Pair<String, String?>? =
        resolveWebDavPlaybackError(rawError) { resId, fallback -> context.localizedStringOrFallback(resId, fallback) }

    private inline fun resolveWebDavPlaybackError(
        rawError: String,
        str: (resId: Int, fallback: String) -> String,
    ): Pair<String, String?>? {
        val e = rawError.lowercase()
        return when {
            "webdav 凭据" in e || "webdav credential" in e ->
                str(R.string.player_err_webdav_cred_title, "WebDAV credentials expired") to
                    str(
                        R.string.player_err_webdav_cred_hint,
                        "Return to Media Sources, edit the connection, and re-enter your password",
                    )
            "webdav 连接不存在" in e || "webdav connection" in e ->
                str(R.string.player_err_webdav_conn_title, "WebDAV connection unavailable") to
                    str(
                        R.string.player_err_webdav_conn_hint,
                        "This connection may have been deleted or its address changed. Return to Media Sources and select it again.",
                    )
            else -> null
        }
    }

    override fun isValidLaunchLocator(request: PlaybackPrepareRequest): Boolean =
        request.url.isNotBlank() && request.mediaKey?.startsWith("webdav:") == true

    override suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val repo = repositoryProvider(context.applicationContext)
        return validateRecentLaunchWithRepository(repo, request, context)
    }

    internal suspend fun validateRecentLaunchWithRepository(
        repo: WebDavConnectionRepository,
        request: PlaybackPrepareRequest,
        context: Context? = null,
    ): PreparedPlaybackTarget {
        val (conn, canonicalUrl) = resolveValidatedConnectionAndCanonicalUrl(repo, request, context)
        return PreparedPlaybackTarget(
            url = canonicalUrl,
            recordUrl = canonicalUrl,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.DENY,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = providerId,
            sourceKind = MediaSourceKind.WEBDAV,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            allowInsecureTls = conn.allowInsecureTls && canonicalUrl.startsWith("https://", ignoreCase = true),
        )
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val repo = repositoryProvider(context.applicationContext)
        return preparePlaybackWithRepository(repo, request, context)
    }

    internal suspend fun preparePlaybackWithRepository(
        repo: WebDavConnectionRepository,
        request: PlaybackPrepareRequest,
        context: Context? = null,
    ): PreparedPlaybackTarget {
        val (conn, canonicalUrl) = resolveValidatedConnectionAndCanonicalUrl(repo, request, context)
        val req = withContext(Dispatchers.IO) { repo.preparePlayback(conn.id, canonicalUrl) }
        return PreparedPlaybackTarget(
            url = req.url,
            recordUrl = canonicalUrl,
            headers = req.headers,
            httpRedirectPolicy = req.redirectPolicy,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = providerId,
            sourceKind = MediaSourceKind.WEBDAV,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            allowInsecureTls = req.allowInsecureTls,
        )
    }

    private suspend fun resolveValidatedConnectionAndCanonicalUrl(
        repo: WebDavConnectionRepository,
        request: PlaybackPrepareRequest,
        context: Context? = null,
    ): Pair<WebDavConnection, String> {
        val conns = withContext(Dispatchers.IO) { repo.loadAll() }
        // 强制先过同源校验，绝不对跨源记录放行
        val conn = selectWebDavConnectionForRecord(conns, request.mediaKey.orEmpty(), request.url)
            ?: error(
                context?.localizedStringOrFallback(
                    R.string.player_err_webdav_conn_missing,
                    "WebDAV connection does not exist or playback URL has a different origin",
                ) ?: "WebDAV connection does not exist or playback URL has a different origin",
            )
        check(!conn.credentialUnavailable) {
            context?.localizedStringOrFallback(
                R.string.player_err_webdav_cred_expired,
                "WebDAV credentials expired; please re-enter your password",
            ) ?: "WebDAV credentials expired; please re-enter your password"
        }
        return conn to request.url
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        val repo = context?.let { repositoryProvider(it.applicationContext) }
        val connId = parseWebDavRecordConnectionId(media.mediaKey.orEmpty())
        val matchedConn = if (connId != null && repo != null) {
            runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
                .firstOrNull { it.id == connId }
        } else {
            null
        }
        val headers = if (media.headers.isNotEmpty()) {
            media.headers
        } else if (connId != null && repo != null) {
            repo.playbackHeaders(connId, media.url)
        } else {
            emptyMap()
        }
        val allowInsecureTls = matchedConn?.allowInsecureTls == true &&
            media.url.startsWith("https://", ignoreCase = true) &&
            webDavUrlsHaveSameOrigin(matchedConn.baseUrl, media.url)

        val rangeHeader = if (offset < 0L) {
            if (offset == Long.MIN_VALUE) return@withContext null
            // 请求从距文件尾 -offset 字节起的尾部区间，并由 streamInputStream 按 maxBytes 截断读取窗口前半段
            "bytes=-${-offset}"
        } else {
            "bytes=$offset-${offset + maxBytes - 1}"
        }
        val requestBuilder = Request.Builder()
            .url(media.url)
            .header("Range", rangeHeader)
        for ((k, v) in headers) {
            requestBuilder.header(k, v)
        }
        val request = requestBuilder.build()

        val client = PlaybackOkHttpFactory.createPlaybackClient(
            initialUrl = media.url,
            redirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
            allowInsecureTls = allowInsecureTls,
            baseClient = okHttpClientProvider(media.url, allowInsecureTls),
            headers = headers,
        )

        val call = client.newCall(request)
        val cancelHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            val response = call.execute()
            response.use { resp ->
                if (resp.code !in 200..299) return@withContext null
                val totalFromRange = StreamingPrefixHasher.parseContentRangeTotal(resp.header("Content-Range"))
                val totalFromLen = resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                val totalSize = totalFromRange
                    ?: media.fileSizeBytes?.takeIf { it > 0L }
                    ?: (if (resp.code == 200) totalFromLen else null)
                val skipBytes = if (resp.code == 200) {
                    if (offset < 0L) {
                        val sz = totalSize ?: return@withContext null
                        (sz + offset).coerceAtLeast(0L)
                    } else {
                        offset
                    }
                } else {
                    0L
                }
                val readBytes = StreamingPrefixHasher.streamInputStream(
                    input = resp.body.byteStream(),
                    skipBytes = skipBytes,
                    maxBytes = maxBytes,
                    onChunk = onChunk,
                )
                call.cancel()
                if (readBytes <= 0L) null else MediaWindowReadResult(bytesRead = readBytes, totalSizeBytes = totalSize)
            }
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (_: Throwable) {
            call.cancel()
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L || suffixes.isEmpty()) return@withContext null
        val repo = context?.let { repositoryProvider(it.applicationContext) }
        val connId = parseWebDavRecordConnectionId(media.mediaKey.orEmpty())
        val matchedConn = if (connId != null && repo != null) {
            runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
                .firstOrNull { it.id == connId }
        } else {
            null
        }
        val baseMediaUrl = media.url.substringBefore('?').substringBefore('#')
        val lastSlash = baseMediaUrl.lastIndexOf('/')
        val lastDot = baseMediaUrl.lastIndexOf('.')
        if (lastSlash < 0 || lastDot <= lastSlash) return@withContext null
        val stemUrl = baseMediaUrl.substring(0, lastDot)
        val stemName = media.title.substringBeforeLast('.', missingDelimiterValue = "").ifBlank {
            baseMediaUrl.substring(lastSlash + 1, lastDot)
        }
        val headers = if (media.headers.isNotEmpty()) {
            media.headers
        } else if (connId != null && repo != null) {
            repo.playbackHeaders(connId, baseMediaUrl)
        } else {
            emptyMap()
        }
        val allowInsecureTls = matchedConn?.allowInsecureTls == true &&
            baseMediaUrl.startsWith("https://", ignoreCase = true) &&
            webDavUrlsHaveSameOrigin(matchedConn.baseUrl, baseMediaUrl)

        val baseClient = PlaybackOkHttpFactory.createPlaybackClient(
            initialUrl = baseMediaUrl,
            redirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
            allowInsecureTls = allowInsecureTls,
            baseClient = okHttpClientProvider(baseMediaUrl, allowInsecureTls),
            headers = headers,
        ).newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        kotlinx.coroutines.withTimeoutOrNull(SIDECAR_PROBE_TIMEOUT_MS) {
            for (rawSuffix in suffixes) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val suffix = rawSuffix.trim().trimStart('.')
                if (suffix.isEmpty()) continue
                val candidateUrl = "$stemUrl.$suffix"
                val reqBuilder = Request.Builder().url(candidateUrl).get()
                for ((k, v) in headers) {
                    reqBuilder.header(k, v)
                }
                val call = baseClient.newCall(reqBuilder.build())
                val cancelHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                try {
                    call.execute().use { resp ->
                        if (resp.code !in 200..299) return@use
                        val contentLength = resp.header("Content-Length")?.toLongOrNull()
                        if (contentLength != null && contentLength > maxBytes) return@use
                        val body = resp.body
                        val bytes = readBoundedBytes(body.byteStream(), maxBytes)
                        if (bytes != null && bytes.isNotEmpty()) {
                            return@withTimeoutOrNull SidecarFile(
                                fileName = "$stemName.$suffix",
                                matchedSuffix = suffix,
                                bytes = bytes,
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    call.cancel()
                    throw cancelled
                } catch (_: Throwable) {
                    call.cancel()
                } finally {
                    cancelHandle?.dispose()
                }
            }
            null
        }
    }

    private suspend fun readBoundedBytes(input: java.io.InputStream, maxBytes: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val repo = context?.let { repositoryProvider(it.applicationContext) } ?: return emptyList()
        return listSiblingSubtitlesWithRepo(repo, mediaKey, videoTitle, preference)
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val repo = context?.let { repositoryProvider(it.applicationContext) } ?: return emptyList()
        return listAllSiblingSubtitlesWithRepo(repo, mediaKey)
    }

    override suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val repo = repositoryProvider(appContext)
        val resolved = resolveConnectionAndDir(repo, media.mediaKey) ?: return@withContext null
        val (conn, dirPath) = resolved
        val settingsStore = settingsStoreProvider(appContext)
        settingsStore.awaitLoaded()
        val sortPreset = settingsStore.state.value.webdavSortPreset
        val source = WebDavSource(conn)
        val entries = runSuspendCatching { source.listFolder(dirPath) }.getOrNull() ?: return@withContext null
        val sorted = WebDavFileSorter.sortInBackground(entries, sortPreset)
        val videos = sorted.filterNot { it.isDirectory }
        if (videos.size <= 1) return@withContext null
        val targetPath = parseWebDavRecordPath(media.mediaKey.orEmpty())
        val matched = videos.firstOrNull { entry ->
            targetPath != null && (
                entry.path == targetPath ||
                    decodeUrlComponentPreservingPlus(entry.path) == decodeUrlComponentPreservingPlus(targetPath)
                )
        } ?: videos.firstOrNull { entry ->
            decodeUrlComponentPreservingPlus(entry.name) == decodeUrlComponentPreservingPlus(media.title)
        } ?: return@withContext null
        source.resolvePlayMediaWithQueue(matched, sorted).playbackQueue?.takeIf { it.items.size > 1 }
    }

    internal suspend fun listSiblingSubtitlesWithRepo(
        repo: WebDavConnectionRepository,
        mediaKey: String?,
        videoTitle: String,
        preference: String,
        clientFactory: (WebDavConnection) -> WebDavClient = { conn ->
            WebDavClient(
                createHttpClient(conn.baseUrl, conn.allowInsecureTls),
                conn.baseUrl,
                conn.username,
                conn.password,
                customHeaders = conn.customHeaders,
            )
        },
    ): List<SiblingSubtitleCandidate> {
        val resolved = resolveConnectionAndDir(repo, mediaKey) ?: return emptyList()
        val (conn, dirPath) = resolved
        val client = clientFactory(conn)
        val entries = runSuspendCatching { client.listDirectoryAll(dirPath) }.getOrDefault(emptyList())
        return SiblingSubtitleMatcher.automaticCandidates(entries, videoTitle, preference)
            .map { entry -> buildWebDavSubtitleCandidate(client, entry, entries, conn.allowInsecureTls) }
    }

    internal suspend fun listAllSiblingSubtitlesWithRepo(
        repo: WebDavConnectionRepository,
        mediaKey: String?,
        clientFactory: (WebDavConnection) -> WebDavClient = { conn ->
            WebDavClient(
                createHttpClient(conn.baseUrl, conn.allowInsecureTls),
                conn.baseUrl,
                conn.username,
                conn.password,
                customHeaders = conn.customHeaders,
            )
        },
    ): List<SiblingSubtitleCandidate> {
        val resolved = resolveConnectionAndDir(repo, mediaKey) ?: return emptyList()
        val (conn, dirPath) = resolved
        val client = clientFactory(conn)
        val entries = runSuspendCatching { client.listDirectoryAll(dirPath) }.getOrDefault(emptyList())
        return SiblingSubtitleMatcher.allSubtitles(entries)
            .map { entry -> buildWebDavSubtitleCandidate(client, entry, entries, conn.allowInsecureTls) }
    }

    private fun buildWebDavSubtitleCandidate(
        client: WebDavClient,
        entry: io.github.beingnoability.uvuplayer.core.media.MediaEntry,
        allEntries: List<io.github.beingnoability.uvuplayer.core.media.MediaEntry>,
        allowInsecureTls: Boolean,
    ): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, entry.name)
        val headers = client.playHeaders()
        fun rangeFactory(path: String, size: Long): () -> MediaByteSource = {
            val url = client.resolvePlayUrl(path)
            HttpRangeByteSource(
                url = url,
                headers = headers,
                client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = url,
                    redirectPolicy = HttpRedirectPolicy.FOLLOW,
                    allowInsecureTls = allowInsecureTls && url.startsWith("https://", ignoreCase = true),
                    headers = headers,
                ),
                knownLength = if (size > 0L) size else -1L,
            )
        }
        return SiblingSubtitleCandidate(
            displayName = entry.name,
            byteSourceFactory = rangeFactory(entry.path, entry.size),
            companionByteSourceFactory = companion?.let { rangeFactory(it.path, it.size) },
        ) { dest ->
            client.downloadTo(entry.path, dest, maxExternalSubtitleBytesFor(entry.name))
        }
    }

    private suspend fun resolveConnectionAndDir(
        repo: WebDavConnectionRepository,
        mediaKey: String?,
    ): Pair<WebDavConnection, String>? {
        val rawKey = mediaKey ?: return null
        if (!rawKey.startsWith("webdav:")) return null
        val rest = rawKey.removePrefix("webdav:")
        val connId = rest.substringBefore(':')
        val filePath = rest.substringAfter(':', missingDelimiterValue = "")
        if (connId.isEmpty() || filePath.isEmpty()) return null
        val conn = runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
            .firstOrNull { it.id == connId } ?: return null
        if (conn.credentialUnavailable) return null
        val dirPath = filePath.substringBeforeLast('/').ifEmpty { "/" }
        return conn to dirPath
    }

    override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> {
        val repo = repositoryProvider(context.applicationContext)
        return repo.loadAll().map { conn ->
            MediaSourceEntryItem(
                providerId = providerId,
                id = conn.id,
                name = conn.name,
                subtitle = conn.baseUrl,
                credentialUnavailable = conn.credentialUnavailable,
                securityBadge = if (conn.allowInsecureTls && conn.baseUrl.startsWith("https://", ignoreCase = true)) {
                    context.localizedStringOrFallback(
                        R.string.player_badge_https_self_signed,
                        "HTTPS (Self-signed)",
                    )
                } else {
                    null
                },
            )
        }
    }

    override fun supportsEdit(itemId: String): Boolean = true

    override suspend fun removeItem(context: Context, itemId: String) {
        repositoryProvider(context.applicationContext).remove(itemId)
    }

    @Composable
    override fun AddChoiceFlow(
        choiceId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (choiceId != CHOICE_ADD_WEBDAV) return
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var operationError by remember { mutableStateOf<String?>(null) }

        AddWebDavConnectionDialog(
            busy = busy,
            operationError = operationError,
            onConfirm = { conn, allowCleartext ->
                if (busy) return@AddWebDavConnectionDialog
                busy = true
                operationError = null
                scope.launch {
                    try {
                        runSuspendCatching { repo.add(conn, allowCleartext = allowCleartext) }.fold(
                            onSuccess = {
                                onItemsUpdated()
                                onDismiss()
                            },
                            onFailure = { err ->
                                // 保存失败仅在弹窗内展示错误，避免取消弹窗后在父页残留过期横幅
                                operationError = err.message?.takeIf { it.isNotBlank() }
                                    ?: context.localizedStringOrFallback(
                                        R.string.player_err_webdav_add_failed,
                                        "Failed to add WebDAV connection. Please try again.",
                                    )
                            },
                        )
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = onDismiss,
        )
    }

    @Composable
    override fun EditItemFlow(
        itemId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val scope = rememberCoroutineScope()
        var initial by remember(itemId) { mutableStateOf<WebDavConnection?>(null) }
        var loaded by remember(itemId) { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var operationError by remember(itemId) { mutableStateOf<String?>(null) }

        LaunchedEffect(repo, itemId) {
            initial = runSuspendCatching { repo.loadAll().firstOrNull { it.id == itemId } }.getOrNull()
            loaded = true
            if (initial == null) onDismiss()
        }

        val target = initial ?: return
        if (!loaded) return
        AddWebDavConnectionDialog(
            initialConnection = target,
            busy = busy,
            operationError = operationError,
            onConfirm = { conn, allowCleartext ->
                if (busy) return@AddWebDavConnectionDialog
                busy = true
                operationError = null
                scope.launch {
                    try {
                        runSuspendCatching { repo.update(conn, allowCleartext = allowCleartext) }.fold(
                            onSuccess = {
                                onItemsUpdated()
                                onDismiss()
                            },
                            onFailure = { err ->
                                operationError = err.message?.takeIf { it.isNotBlank() }
                                    ?: context.localizedStringOrFallback(
                                        R.string.player_err_webdav_edit_failed,
                                        "Failed to update WebDAV connection. Please try again.",
                                    )
                            },
                        )
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = onDismiss,
        )
    }

    @Composable
    override fun BrowserContent(
        itemId: String,
        initialPath: String?,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val store = remember(context) { settingsStoreProvider(context) }
        val playbackRepo = remember(context) { PlaybackRecordRepositoryImpl.get(context) }
        WebDavBrowserScreen(
            onPlay = onPlay,
            repository = repo,
            settingsStore = store,
            playbackRepository = playbackRepo,
            initialConnectionId = itemId,
            initialPath = initialPath,
            onExit = onExit,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val uiContext = LocalContext.current
        val context = uiContext.applicationContext
        val store = remember(context) { settingsStoreProvider(context) }
        val state by store.state.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()

        LaunchedEffect(store) {
            store.awaitLoaded()
        }

        val firstRequester = LocalTvSettingsFirstFocusRequester.current
        val depthOptions = ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS.map { depth ->
            UvUSegmentedOption(value = depth, label = formatBrowserSearchDepthLabel(uiContext, depth))
        }
        // 跨协议文件浏览设置收敛为 2 项：自动进季与统一搜索递归深度（WebDAV / SMB 共享生效）
        UvUSwitchRow(
            title = stringResource(R.string.player_settings_auto_season_title),
            subtitle = stringResource(R.string.player_settings_auto_season_subtitle),
            checked = state.webdavAutoEnterSeasonFolder,
            onCheckedChange = { v -> scope.launch { store.update { it.copy(webdavAutoEnterSeasonFolder = v) } } },
            modifier = if (firstRequester != null) Modifier.focusRequester(firstRequester) else Modifier,
        )
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.player_settings_search_depth_title),
            subtitle = stringResource(R.string.player_settings_search_depth_subtitle),
            options = depthOptions,
            selectedValue = state.webdavSearchDepthLimit,
            onSelect = { depth -> scope.launch { store.update { it.copy(webdavSearchDepthLimit = depth) } } },
            isTv = isTv,
        )
    }

    companion object {
        const val CHOICE_ADD_WEBDAV = "add_webdav"
        private const val SIDECAR_PROBE_TIMEOUT_MS = 2_000L
    }
}
