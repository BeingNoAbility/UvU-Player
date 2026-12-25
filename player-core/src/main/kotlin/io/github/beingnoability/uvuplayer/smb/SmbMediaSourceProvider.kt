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
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.OrderedChapterSibling
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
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
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.ui.source.AddSmbConnectionDialog
import io.github.beingnoability.uvuplayer.ui.source.SmbBrowserScreen
import io.github.beingnoability.uvuplayer.util.Crypto
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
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
        AddSourceChoice(CHOICE_ADD_SMB, "SMB Network Share (SMB2/3)"),
    )

    override fun resolveAddChoices(context: Context): List<AddSourceChoice> = listOf(
        AddSourceChoice(
            CHOICE_ADD_SMB,
            context.localizedStringOrFallback(R.string.player_source_smb_choice, "SMB Network Share (SMB2/3)"),
        ),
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
        if (target.logicalPath.isNotBlank()) return target.logicalPath
        val locator = SmbPlaybackLocator.parse(target.recordUrl.ifBlank { target.url }) ?: return ""
        return locator.path.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
    }

    override fun formatPlaybackError(rawError: String): Pair<String, String?>? =
        resolveSmbPlaybackError(rawError) { _, fallback -> fallback }

    override fun formatPlaybackError(context: Context, rawError: String): Pair<String, String?>? =
        resolveSmbPlaybackError(rawError) { resId, fallback -> context.localizedStringOrFallback(resId, fallback) }

    private inline fun resolveSmbPlaybackError(
        rawError: String,
        str: (resId: Int, fallback: String) -> String,
    ): Pair<String, String?>? {
        val e = rawError.lowercase()
        return when {
            PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.SMB_CREDENTIAL_ERROR_TOKENS) ->
                str(R.string.player_err_smb_cred_title, "SMB credentials unavailable") to
                    str(R.string.player_err_smb_cred_hint, "Return to Media Sources and re-enter the password to retry")
            PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.SMB_CONN_MISSING_ERROR_TOKENS) ->
                str(R.string.player_err_smb_conn_missing_title, "SMB connection not found") to
                    str(
                        R.string.player_err_smb_conn_missing_hint,
                        "This connection may have been deleted. Return to Media Sources and select it again.",
                    )
            PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.SMB_CONN_FAILED_ERROR_TOKENS) ->
                str(R.string.player_err_smb_conn_failed_title, "SMB connection failed") to
                    str(
                        R.string.player_err_smb_conn_failed_hint,
                        "Check your network, NAS address, share name, and account credentials",
                    )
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
        return validatePlaybackWithRepository(repo, request, context)
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val repo = testRepository ?: repositoryProvider(context.applicationContext)
        return validatePlaybackWithRepository(repo, request, context)
    }

    internal suspend fun validatePlaybackWithRepository(
        repo: SmbConnectionRepository,
        request: PlaybackPrepareRequest,
        context: Context? = null,
    ): PreparedPlaybackTarget {
        val locator = SmbPlaybackLocator.parse(request.url)
            ?: error(
                context?.localizedStringOrFallback(
                    R.string.player_err_smb_invalid_url,
                    "Invalid SMB playback URL",
                ) ?: "Invalid SMB playback URL",
            )
        val connection = withContext(Dispatchers.IO) {
            repo.loadAll().firstOrNull { it.id == locator.connectionId }
        } ?: error(
            context?.localizedStringOrFallback(
                R.string.player_err_smb_conn_missing,
                "SMB connection does not exist. Return to Media Sources and select again.",
            ) ?: "SMB connection does not exist. Return to Media Sources and select again.",
        )
        check(!connection.credentialUnavailable) {
            context?.localizedStringOrFallback(
                R.string.player_err_smb_cred_unavailable,
                "SMB credentials unavailable. Please re-enter the password.",
            ) ?: "SMB credentials unavailable. Please re-enter the password."
        }
        val cleanShare = connection.share.replace('\\', '/').trim('/')
        val cleanRelPath = locator.path.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
        val logicalPath = listOf(cleanShare, cleanRelPath).filter { it.isNotEmpty() }.joinToString("/")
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
            logicalPath = logicalPath,
            byteSessionFactory = createSmbByteSessionFactory(connection, locator.path),
        )
    }

    override suspend fun listOrderedChapterSiblings(
        context: Context,
        target: PreparedPlaybackTarget,
    ): List<OrderedChapterSibling> = withContext(Dispatchers.IO) {
        val locator = SmbPlaybackLocator.parse(target.recordUrl.ifBlank { target.url }) ?: return@withContext emptyList()
        if (!locator.path.endsWith(".mkv", ignoreCase = true)) return@withContext emptyList()
        val repo = testRepository ?: repositoryProvider(context.applicationContext)
        val conn = runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
            .firstOrNull { it.id == locator.connectionId } ?: return@withContext emptyList()
        if (conn.credentialUnavailable) return@withContext emptyList()
        val normalizedPath = locator.path.replace('\\', '/')
        val parentDir = normalizedPath.substringBeforeLast('/', "")
        val currentFileName = normalizedPath.substringAfterLast('/')
        val names = runSuspendCatching {
            AndroidSmbClient(conn).use { client ->
                client.list(parentDir)
                    .asSequence()
                    .filter { !it.isDirectory }
                    .map { it.name }
                    .filter { name ->
                        !name.equals(currentFileName, ignoreCase = true) &&
                            (name.endsWith(".mkv", ignoreCase = true) || name.endsWith(".mka", ignoreCase = true))
                    }
                    .take(64)
                    .toList()
            }
        }.getOrDefault(emptyList())
        names.map { sibName ->
            val sibPath = if (parentDir.isEmpty()) sibName else "$parentDir/$sibName"
            OrderedChapterSibling(fileName = sibName) {
                val s = SmbPlaybackSession(conn)
                val inner = try {
                    s.openByteSource(sibPath)
                } catch (t: Throwable) {
                    runCatching { s.close() }
                    throw t
                }
                object : MediaByteSource by inner {
                    override fun abort() {
                        runCatching { inner.abort() }
                        runCatching { s.abortSession() }
                    }

                    override fun close() {
                        runCatching { inner.close() }
                        runCatching { s.close() }
                    }
                }
            }
        }
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        val locator = SmbPlaybackLocator.parse(media.url) ?: return@withContext null
        val repo = context?.let { repositoryProvider(it.applicationContext) } ?: return@withContext null
        val conn = repo.loadAll().firstOrNull { it.id == locator.connectionId } ?: return@withContext null
        if (conn.credentialUnavailable) return@withContext null
        streamSmbConnectionWindow(conn, locator.path, offset, maxBytes, onChunk)
    }

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L || suffixes.isEmpty()) return@withContext null
        val locator = SmbPlaybackLocator.parse(media.url) ?: parseLocatorFromMediaKey(media.mediaKey) ?: return@withContext null
        val repo = testRepository ?: context?.let { repositoryProvider(it.applicationContext) } ?: return@withContext null
        val conn = runSuspendCatching { repo.loadAll() }.getOrDefault(emptyList())
            .firstOrNull { it.id == locator.connectionId } ?: return@withContext null
        if (conn.credentialUnavailable) return@withContext null
        loadSmbConnectionSiblingSidecar(conn, locator.path, suffixes, maxBytes)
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
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        settingsRepo.awaitLoaded()
        val sortPreset = settingsRepo.state.value.browser.sortPreset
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
    ): SiblingSubtitleCandidate =
        buildSmbSubtitleCandidateShared(conn, entry, allEntries, sourceFactory)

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
                                operationError = err.message?.takeIf { it.isNotBlank() }
                                    ?: context.localizedStringOrFallback(
                                        R.string.player_err_smb_add_failed,
                                        "Failed to add SMB connection. Please try again.",
                                    )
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
                                operationError = err.message?.takeIf { it.isNotBlank() }
                                    ?: context.localizedStringOrFallback(
                                        R.string.player_err_smb_edit_failed,
                                        "Failed to update SMB connection. Please try again.",
                                    )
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
        initialPath: String?,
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
            initialPath = initialPath,
            onExit = onExit,
        )
    }

    companion object {
        const val CHOICE_ADD_SMB = "add_smb"
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val SIDECAR_PROBE_TIMEOUT_MS = 2_000L

        internal fun createSmbByteSessionFactory(
            connection: SmbConnection,
            relativePath: String,
        ): PlaybackByteSessionFactory {
            val parentDir = relativePath.replace('\\', '/').substringBeforeLast('/', "")
            return PlaybackByteSessionFactory {
                val inner = SmbPlaybackSession(connection)
                object : PlaybackByteSession {
                    override val isClosedOrAborted: Boolean
                        get() = inner.isClosedOrAborted()

                    override fun openMainByteSource(): MediaByteSource =
                        inner.openByteSource(relativePath)

                    override fun openSiblingByteSource(siblingFileName: String): MediaByteSource {
                        val sibPath = if (parentDir.isEmpty()) siblingFileName else "$parentDir/$siblingFileName"
                        return inner.openByteSource(sibPath)
                    }

                    override fun registerOnClose(listener: () -> Unit) {
                        inner.registerOnClose(listener)
                    }

                    override fun abortSession() {
                        inner.abortSession()
                    }

                    override fun close() {
                        inner.close()
                    }
                }
            }
        }

        internal suspend fun streamSmbConnectionWindow(
            conn: SmbConnection,
            relativePath: String,
            offset: Long,
            maxBytes: Long,
            onChunk: (buffer: ByteArray, length: Int) -> Unit,
        ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
            if (maxBytes <= 0L || conn.credentialUnavailable) return@withContext null
            AndroidSmbClient(conn).use { client ->
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) client.abort()
                }
                try {
                    client.openRead(relativePath).use { source ->
                        if (source.size <= 0L) return@withContext null
                        val start = if (offset < 0L) (source.size + offset).coerceAtLeast(0L) else offset
                        if (start >= source.size) return@withContext null
                        val limit = minOf(maxBytes, source.size - start)
                        val buf = ByteArray(STREAM_BUFFER_BYTES)
                        var readTotal = 0L
                        while (readTotal < limit) {
                            currentCoroutineContext().ensureActive()
                            val want = minOf(buf.size.toLong(), limit - readTotal).toInt()
                            val n = source.read(start + readTotal, buf, want)
                            if (n <= 0) break
                            onChunk(buf, n)
                            readTotal += n
                        }
                        if (readTotal <= 0L) null else MediaWindowReadResult(bytesRead = readTotal, totalSizeBytes = source.size)
                    }
                } finally {
                    cancelHandle?.dispose()
                }
            }
        }

        internal suspend fun loadSmbConnectionSiblingSidecar(
            conn: SmbConnection,
            relativePath: String,
            suffixes: List<String>,
            maxBytes: Long,
        ): SidecarFile? = withContext(Dispatchers.IO) {
            if (maxBytes <= 0L || suffixes.isEmpty() || conn.credentialUnavailable) return@withContext null
            val normalizedPath = relativePath.replace('\\', '/').trimStart('/')
            val lastSlash = normalizedPath.lastIndexOf('/')
            val lastDot = normalizedPath.lastIndexOf('.')
            val stemPath = if (lastDot > lastSlash) normalizedPath.substring(0, lastDot) else normalizedPath
            if (stemPath.isBlank()) return@withContext null

            val candidatePairs = suffixes.mapNotNull { rawSuffix ->
                val suffix = rawSuffix.trim().trimStart('.')
                if (suffix.isEmpty()) null else ("$stemPath.$suffix" to suffix)
            }
            if (candidatePairs.isEmpty()) return@withContext null
            val suffixByPath = candidatePairs.toMap()

            withTimeoutOrNull(SIDECAR_PROBE_TIMEOUT_MS) {
                runSuspendCatching {
                    AndroidSmbClient(conn).use { client ->
                        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                            if (cause != null) client.abort()
                        }
                        try {
                            currentCoroutineContext().ensureActive()
                            val hit = client.readFirstExistingFile(candidatePairs.map { it.first }, maxBytes)
                                ?: return@runSuspendCatching null
                            val matchedSuffix = suffixByPath[hit.first] ?: hit.first.substringAfterLast('.', "")
                            SidecarFile(
                                fileName = hit.first.substringAfterLast('/'),
                                matchedSuffix = matchedSuffix,
                                bytes = hit.second,
                            )
                        } finally {
                            cancelHandle?.dispose()
                        }
                    }
                }.getOrNull()
            }
        }

        internal suspend fun listSmbConnectionSiblingSubtitles(
            conn: SmbConnection,
            relativePath: String,
            videoTitle: String,
            preference: String,
            sourceFactory: (SmbConnection) -> io.github.beingnoability.uvuplayer.core.media.MediaSource = ::SmbSource,
        ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
            if (conn.credentialUnavailable) return@withContext emptyList()
            val normalizedPath = relativePath.replace('\\', '/').trimStart('/')
            val dirPath = normalizedPath.substringBeforeLast('/', missingDelimiterValue = "")
            val entries = runSuspendCatching {
                sourceFactory(conn).use { it.listFolderAll(dirPath) }
            }.getOrDefault(emptyList())
            SiblingSubtitleMatcher.automaticCandidates(entries, videoTitle, preference)
                .map { entry -> buildSmbSubtitleCandidateShared(conn, entry, entries, sourceFactory) }
        }

        internal suspend fun listAllSmbConnectionSiblingSubtitles(
            conn: SmbConnection,
            relativePath: String,
            sourceFactory: (SmbConnection) -> io.github.beingnoability.uvuplayer.core.media.MediaSource = ::SmbSource,
        ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
            if (conn.credentialUnavailable) return@withContext emptyList()
            val normalizedPath = relativePath.replace('\\', '/').trimStart('/')
            val dirPath = normalizedPath.substringBeforeLast('/', missingDelimiterValue = "")
            val entries = runSuspendCatching {
                sourceFactory(conn).use { it.listFolderAll(dirPath) }
            }.getOrDefault(emptyList())
            SiblingSubtitleMatcher.allSubtitles(entries)
                .map { entry -> buildSmbSubtitleCandidateShared(conn, entry, entries, sourceFactory) }
        }

        internal suspend fun listSmbConnectionSiblingVideos(
            conn: SmbConnection,
            relativePath: String,
        ): List<io.github.beingnoability.uvuplayer.core.media.MediaEntry> = withContext(Dispatchers.IO) {
            if (conn.credentialUnavailable) return@withContext emptyList()
            val normalizedPath = relativePath.replace('\\', '/').trimStart('/')
            val parentDir = normalizedPath.substringBeforeLast('/', missingDelimiterValue = "")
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
            }.getOrDefault(emptyList())
            rawEntries.filter { !it.isDirectory && isVideoFile(it.name) }
        }

        internal fun buildSmbSubtitleCandidateShared(
            conn: SmbConnection,
            entry: io.github.beingnoability.uvuplayer.core.media.MediaEntry,
            allEntries: List<io.github.beingnoability.uvuplayer.core.media.MediaEntry>,
            sourceFactory: (SmbConnection) -> io.github.beingnoability.uvuplayer.core.media.MediaSource,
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
