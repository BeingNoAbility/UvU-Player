package io.github.beingnoability.uvuplayer.smb

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.media.MediaPrefixHash
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.media.resolvePlayMediaWithQueue
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.ui.source.AddSmbConnectionDialog
import io.github.beingnoability.uvuplayer.ui.source.SmbBrowserScreen
import io.github.beingnoability.uvuplayer.util.Crypto
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStoreProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SmbMediaSourceProvider internal constructor(
    private val repositoryProvider: (Context) -> SmbConnectionRepository = SmbConnectionRepositoryProvider::get,
    private val testRepository: SmbConnectionRepository? = null,
    private val sourceFactory: (SmbConnection) -> MediaSource = ::SmbSource,
) : MediaSourceProvider {

    constructor() : this(
        repositoryProvider = SmbConnectionRepositoryProvider::get,
        testRepository = null,
        sourceFactory = ::SmbSource,
    )

    override val providerId: String = "SMB"
    override val displayName: String = "SMB"
    override val defaultSourceKind: MediaSourceKind = MediaSourceKind.SMB
    override val addChoices: List<AddSourceChoice> = listOf(
        AddSourceChoice(CHOICE_ADD_SMB, "SMB 网络共享 (SMB2/3)"),
    )

    override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean =
        mediaKey?.startsWith("smb:") == true

    override fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: target.recordUrl.ifBlank { target.url }

    override fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String): String =
        recordKey

    override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        ExtensionSourceKind.SMB

    override fun resolveLogicalPath(target: PreparedPlaybackTarget): String {
        val locator = SmbPlaybackLocator.parse(target.recordUrl.ifBlank { target.url }) ?: return ""
        val relPath = locator.path.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
        val share = target.smbConnection?.share
            ?.replace('\\', '/')
            ?.trim('/')
            .orEmpty()
        return listOf(share, relPath).filter { it.isNotEmpty() }.joinToString("/")
    }

    override fun formatPlaybackError(rawError: String): Pair<String, String?>? {
        val e = rawError.lowercase()
        return when {
            "smb 凭据" in e ->
                "SMB 凭据不可用" to "请返回媒体源重新输入密码后重试"
            "smb 连接不存在" in e ->
                "SMB 连接不存在" to "该连接可能已被删除，请返回媒体源重新选择"
            "smb 连接失败" in e || "smb 播放会话" in e ->
                "SMB 连接失败" to "请检查网络、NAS 地址、共享名和账号设置"
            else -> null
        }
    }

    override fun isValidLaunchLocator(request: PlaybackPrepareRequest): Boolean =
        request.url.isNotBlank() && SmbPlaybackLocator.parse(request.url) != null

    override suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val repo = testRepository ?: repositoryProvider(context.applicationContext)
        return validatePlaybackWithRepository(repo, request)
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val repo = testRepository ?: repositoryProvider(context.applicationContext)
        return validatePlaybackWithRepository(repo, request)
    }

    internal suspend fun validatePlaybackWithRepository(
        repo: SmbConnectionRepository,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val locator = SmbPlaybackLocator.parse(request.url) ?: error("SMB 播放地址无效")
        val connection = withContext(Dispatchers.IO) {
            repo.loadAll().firstOrNull { it.id == locator.connectionId }
        } ?: error("SMB 连接不存在，请返回媒体源重新选择")
        check(!connection.credentialUnavailable) { "SMB 凭据不可用，请重新输入密码" }
        return PreparedPlaybackTarget(
            url = request.url,
            recordUrl = request.url,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.DENY,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = providerId,
            sourceKind = MediaSourceKind.SMB,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
            smbConnection = connection,
            smbRelativePath = locator.path,
        )
    }

    override suspend fun computePrefixMd5AndSize(
        context: Context?,
        media: PlayableMedia,
        maxBytes: Long,
    ): MediaPrefixHash? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        val locator = SmbPlaybackLocator.parse(media.url) ?: return@withContext null
        val repo = context?.let { repositoryProvider(it.applicationContext) } ?: return@withContext null
        val conn = repo.loadAll().firstOrNull { it.id == locator.connectionId } ?: return@withContext null
        if (conn.credentialUnavailable) return@withContext null
        AndroidSmbClient(conn).use { client ->
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) client.abort()
            }
            try {
                client.openRead(locator.path).use { source ->
                    if (source.size <= 0L) return@withContext null
                    val limit = minOf(maxBytes, source.size)
                    val acc = Crypto.md5Accumulator()
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    var offset = 0L
                    while (offset < limit) {
                        currentCoroutineContext().ensureActive()
                        val want = minOf(buf.size.toLong(), limit - offset).toInt()
                        val n = source.read(offset, buf, want)
                        if (n <= 0) break
                        acc.update(buf, 0, n)
                        offset += n
                    }
                    if (offset <= 0L) null else MediaPrefixHash(sizeBytes = source.size, prefixMd5Hex = acc.hexDigest())
                }
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L || suffixes.isEmpty()) return@withContext null
        val locator = SmbPlaybackLocator.parse(media.url) ?: parseLocatorFromMediaKey(media.mediaKey) ?: return@withContext null
        val repo = testRepository ?: context?.let { repositoryProvider(it.applicationContext) } ?: return@withContext null
        val conn = runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
            .firstOrNull { it.id == locator.connectionId } ?: return@withContext null
        if (conn.credentialUnavailable) return@withContext null
        val normalizedPath = locator.path.replace('\\', '/').trimStart('/')
        val lastSlash = normalizedPath.lastIndexOf('/')
        val lastDot = normalizedPath.lastIndexOf('.')
        val stemPath = if (lastDot > lastSlash) normalizedPath.substring(0, lastDot) else normalizedPath
        if (stemPath.isBlank()) return@withContext null

        withTimeoutOrNull(SIDECAR_PROBE_TIMEOUT_MS) {
            runSuspendCatching {
                AndroidSmbClient(conn).use { client ->
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) client.abort()
                    }
                    try {
                        for (rawSuffix in suffixes) {
                            currentCoroutineContext().ensureActive()
                            val suffix = rawSuffix.trim().trimStart('.')
                            if (suffix.isEmpty()) continue
                            val candidatePath = "$stemPath.$suffix"
                            val bytes = runSuspendCatching {
                                client.openRead(candidatePath).use { source ->
                                    if (source.size !in 1L..maxBytes) return@use null
                                    val sizeInt = source.size.toInt()
                                    val out = ByteArray(sizeInt)
                                    var offset = 0
                                    while (offset < sizeInt) {
                                        currentCoroutineContext().ensureActive()
                                        val n = source.read(offset.toLong(), out, sizeInt - offset)
                                        if (n <= 0) break
                                        offset += n
                                    }
                                    if (offset > 0) out.copyOf(offset) else null
                                }
                            }.getOrNull()
                            if (bytes != null) return@use bytes
                        }
                        null
                    } finally {
                        cancelHandle?.dispose()
                    }
                }
            }.getOrNull()
        }
    }

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val repo = testRepository ?: context?.let { repositoryProvider(it.applicationContext) } ?: return emptyList()
        return listSiblingSubtitlesWithRepo(repo, mediaKey, videoTitle, preference)
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val repo = testRepository ?: context?.let { repositoryProvider(it.applicationContext) } ?: return emptyList()
        return listAllSiblingSubtitlesWithRepo(repo, mediaKey)
    }

    override suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val repo = testRepository ?: repositoryProvider(appContext)
        val resolved = resolveConnectionAndDir(repo, media.mediaKey) ?: return@withContext null
        val (conn, parentDir) = resolved
        val settingsStore = WebDavSettingsStoreProvider.get(appContext)
        settingsStore.awaitLoaded()
        val sortPreset = settingsStore.state.value.webdavSortPreset
        val rawEntries = runSuspendCatching {
            AndroidSmbClient(conn).use { smb ->
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) smb.abort()
                }
                try {
                    smb.list(parentDir)
                } finally {
                    cancelHandle?.dispose()
                }
            }
        }.getOrNull() ?: return@withContext null
        val filtered = rawEntries.filter { it.isDirectory || isVideoFile(it.name) }
        val sorted = WebDavFileSorter.sortInBackground(filtered, sortPreset)
        val videos = sorted.filterNot { it.isDirectory }
        if (videos.size <= 1) return@withContext null
        val targetPath = parseLocatorFromMediaKey(media.mediaKey)?.path?.replace('\\', '/')?.trim('/')
        val matched = videos.firstOrNull { entry ->
            targetPath != null && entry.path.replace('\\', '/').trim('/').equals(targetPath, ignoreCase = true)
        } ?: videos.firstOrNull { entry ->
            entry.name.equals(media.title, ignoreCase = true)
        } ?: return@withContext null
        sourceFactory(conn).use { src ->
            src.resolvePlayMediaWithQueue(matched, sorted).playbackQueue?.takeIf { it.items.size > 1 }
        }
    }

    internal suspend fun listSiblingSubtitlesWithRepo(
        repo: SmbConnectionRepository,
        mediaKey: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        val resolved = resolveConnectionAndDir(repo, mediaKey) ?: return@withContext emptyList()
        val (conn, dirPath) = resolved
        val entries = runSuspendCatching {
            sourceFactory(conn).use { it.listFolderAll(dirPath) }
        }.getOrDefault(emptyList())
        SiblingSubtitleMatcher.automaticCandidates(entries, videoTitle, preference)
            .map { entry -> buildSmbSubtitleCandidate(conn, entry, entries) }
    }

    internal suspend fun listAllSiblingSubtitlesWithRepo(
        repo: SmbConnectionRepository,
        mediaKey: String?,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        val resolved = resolveConnectionAndDir(repo, mediaKey) ?: return@withContext emptyList()
        val (conn, dirPath) = resolved
        val entries = runSuspendCatching {
            sourceFactory(conn).use { it.listFolderAll(dirPath) }
        }.getOrDefault(emptyList())
        SiblingSubtitleMatcher.allSubtitles(entries)
            .map { entry -> buildSmbSubtitleCandidate(conn, entry, entries) }
    }

    private fun buildSmbSubtitleCandidate(
        conn: SmbConnection,
        entry: io.github.beingnoability.uvuplayer.core.media.MediaEntry,
        allEntries: List<io.github.beingnoability.uvuplayer.core.media.MediaEntry>,
    ): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, entry.name)
        val openSource: (String) -> () -> MediaByteSource = { relPath ->
            {
                val session = SmbPlaybackSession(conn)
                val inner = try {
                    session.openByteSource(relPath)
                } catch (t: Throwable) {
                    runCatching { session.close() }
                    throw t
                }
                object : MediaByteSource by inner {
                    override fun abort() {
                        runCatching { inner.abort() }
                        runCatching { session.abortSession() }
                    }

                    override fun close() {
                        runCatching { inner.close() }
                        runCatching { session.close() }
                    }
                }
            }
        }
        return SiblingSubtitleCandidate(
            displayName = entry.name,
            byteSourceFactory = openSource(entry.path),
            companionByteSourceFactory = companion?.let { openSource(it.path) },
        ) { dest ->
            sourceFactory(conn).use {
                it.downloadToFile(entry.path, dest, maxExternalSubtitleBytesFor(entry.name))
            }
        }
    }

    private suspend fun resolveConnectionAndDir(
        repo: SmbConnectionRepository,
        mediaKey: String?,
    ): Pair<SmbConnection, String>? {
        val locator = parseLocatorFromMediaKey(mediaKey) ?: return null
        val conn = runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
            .firstOrNull { it.id == locator.connectionId } ?: return null
        if (conn.credentialUnavailable) return null
        val normalizedPath = locator.path.replace('\\', '/').trimStart('/')
        val parentDir = normalizedPath.substringBeforeLast('/', missingDelimiterValue = "")
        return conn to parentDir
    }

    override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> {
        val repo = repositoryProvider(context.applicationContext)
        return repo.loadAll().map { conn ->
            MediaSourceEntryItem(
                providerId = providerId,
                id = conn.id,
                name = conn.name,
                subtitle = "${conn.host}:${conn.port}\\${conn.share}",
                credentialUnavailable = conn.credentialUnavailable,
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
        if (choiceId != CHOICE_ADD_SMB) return
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var operationError by remember { mutableStateOf<String?>(null) }

        AddSmbConnectionDialog(
            busy = busy,
            operationError = operationError,
            onConfirm = { connection ->
                if (busy) return@AddSmbConnectionDialog
                busy = true
                operationError = null
                scope.launch {
                    try {
                        runSuspendCatching { repo.add(connection) }.fold(
                            onSuccess = {
                                onItemsUpdated()
                                onDismiss()
                            },
                            onFailure = { err ->
                                operationError = err.message?.takeIf { it.isNotBlank() } ?: "SMB 添加失败，请重试"
                            },
                        )
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { if (!busy) onDismiss() },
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
        var initial by remember(itemId) { mutableStateOf<SmbConnection?>(null) }
        var busy by remember { mutableStateOf(false) }
        var operationError by remember(itemId) { mutableStateOf<String?>(null) }

        LaunchedEffect(repo, itemId) {
            val found = runSuspendCatching { repo.loadAll().firstOrNull { it.id == itemId } }.getOrNull()
            if (found == null) onDismiss() else initial = found
        }

        val target = initial ?: return
        AddSmbConnectionDialog(
            initialConnection = target,
            busy = busy,
            operationError = operationError,
            onConfirm = { updated ->
                if (busy) return@AddSmbConnectionDialog
                busy = true
                operationError = null
                scope.launch {
                    try {
                        runSuspendCatching { repo.update(updated) }.fold(
                            onSuccess = {
                                onItemsUpdated()
                                onDismiss()
                            },
                            onFailure = { err ->
                                operationError = err.message?.takeIf { it.isNotBlank() } ?: "SMB 编辑失败，请重试"
                            },
                        )
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { if (!busy) onDismiss() },
        )
    }

    @Composable
    override fun BrowserContent(
        itemId: String,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val playbackRepo = remember(context) { PlaybackRecordRepositoryImpl.get(context) }
        var connection by remember(itemId) { mutableStateOf<SmbConnection?>(null) }

        LaunchedEffect(repo, itemId) {
            val found = runSuspendCatching { repo.loadAll().firstOrNull { it.id == itemId } }.getOrNull()
            if (found == null) onExit() else connection = found
        }

        val conn = connection ?: return
        SmbBrowserScreen(
            onPlay = onPlay,
            connection = conn,
            playbackRepository = playbackRepo,
            onExit = onExit,
        )
    }

    companion object {
        const val CHOICE_ADD_SMB = "add_smb"
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val SIDECAR_PROBE_TIMEOUT_MS = 2_000L

        internal fun parseLocatorFromMediaKey(mediaKey: String?): SmbPlaybackLocator? {
            if (mediaKey.isNullOrBlank()) return null
            if (mediaKey.startsWith("smb:")) {
                val rest = mediaKey.removePrefix("smb:")
                val connId = rest.substringBefore(':')
                val filePath = rest.substringAfter(':', missingDelimiterValue = "")
                if (connId.isNotBlank() && filePath.isNotBlank()) {
                    return SmbPlaybackLocator(connId, filePath)
                }
            }
            return SmbPlaybackLocator.parse(mediaKey)
        }
    }
}
