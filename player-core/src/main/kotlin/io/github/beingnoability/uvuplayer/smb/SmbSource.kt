package io.github.beingnoability.uvuplayer.smb

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.domain.BrowserSearchDefaults
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Android SMB2/3 路径型媒体源。 */
class SmbSource(
    private val connection: SmbConnection,
) : MediaSource {
    override val kind: MediaSourceKind = MediaSourceKind.SMB
    override val displayName: String = connection.name

    private fun client(): AndroidSmbClient = AndroidSmbClient(connection)

    override suspend fun listFolder(path: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        client().use { it.list(path) }
    }

    suspend fun searchFiles(
        keyword: String,
        startPath: String,
        depthLimit: Int,
        maxResults: Int = BrowserSearchDefaults.DEFAULT_SEARCH_MAX_RESULTS,
        timeoutMs: Long = BrowserSearchDefaults.DEFAULT_SEARCH_TIMEOUT_SECONDS * 1_000L,
        onProgress: ((searched: Int, found: Int) -> Unit)? = null,
        onResultFound: ((WebDavSearchResult) -> Unit)? = null,
        onStopRequested: (() -> Boolean)? = null,
    ): List<WebDavSearchResult> = withContext(Dispatchers.IO) {
        client().use { smb ->
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) smb.abort()
            }
            try {
                smb.searchRecursive(
                    startPath = startPath,
                    keyword = keyword,
                    options = SmbSearchOptions(
                        maxDepth = depthLimit,
                        maxResults = maxResults,
                        timeoutMs = timeoutMs,
                        connectionId = connection.id,
                        onProgress = onProgress,
                        onResultFound = onResultFound,
                        onStopRequested = onStopRequested,
                    ),
                )
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia =
        PlayableMedia(
            url = SmbPlaybackLocator(connection.id, entry.path).toUrl(),
            title = entry.name,
            sourceKind = MediaSourceKind.SMB,
            mediaKey = MediaKeys.smb(connection.id, entry.path),
            fileSizeBytes = entry.size.takeIf { it > 0L },
        )

    override suspend fun testConnection(): Boolean = testConnectionDetailed() is ConnectionTestResult.Success

    suspend fun testConnectionDetailed(): ConnectionTestResult = withContext(Dispatchers.IO) {
        try {
            client().use { smb ->
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) smb.abort()
                }
                try {
                    smb.list("")
                    ConnectionTestResult.Success
                } finally {
                    cancelHandle?.dispose()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            classifySmbConnectionError(error)
        }
    }

    private fun classifySmbConnectionError(error: Throwable): ConnectionTestResult {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is SMBApiException) {
                val statusName = cur.status?.name.orEmpty()
                return when {
                    cur.status == NtStatus.STATUS_LOGON_FAILURE ||
                        cur.status == NtStatus.STATUS_ACCESS_DENIED ||
                        "LOGON" in statusName ||
                        "PASSWORD" in statusName ||
                        "ACCOUNT" in statusName ||
                        "ACCESS_DENIED" in statusName ->
                        ConnectionTestResult.AuthFailed()
                    cur.status == NtStatus.STATUS_BAD_NETWORK_NAME ->
                        ConnectionTestResult.Unreachable("Share name not found; check the share name spelling")
                    else -> ConnectionTestResult.Unreachable(statusName.ifBlank { cur.message })
                }
            }
            cur = cur.cause
            depth++
        }
        return ConnectionTestResult.Unreachable(error.message?.take(120))
    }

    override suspend fun readTextFile(path: String): String? = withContext(Dispatchers.IO) {
        runSuspendCatching {
            client().use { smb ->
                smb.openRead(path).use { source ->
                    if (source.size !in 0L..MAX_TEXT_FILE_BYTES) return@runSuspendCatching null
                    val output = ByteArrayOutputStream(source.size.toInt())
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    var offset = 0L
                    while (offset < source.size) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(
                            offset,
                            buffer,
                            (source.size - offset).coerceAtMost(buffer.size.toLong()).toInt(),
                        )
                        if (count <= 0) return@runSuspendCatching null
                        output.write(buffer, 0, count)
                        offset += count
                    }
                    output.toString(Charsets.UTF_8.name())
                }
            }
        }.getOrNull()
    }

    override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean =
        withContext(Dispatchers.IO) {
            var succeeded = false
            try {
                succeeded = runSuspendCatching {
                    if (maxBytes < 0L) return@runSuspendCatching false
                    dest.parentFile?.mkdirs()
                    client().use { smb ->
                        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                            if (cause is CancellationException) smb.abort()
                        }
                        try {
                            smb.openRead(path).use { source ->
                                if (source.size > maxBytes) return@runSuspendCatching false
                                dest.outputStream().use { output ->
                                    var offset = 0L
                                    val buffer = ByteArray(DEFAULT_COPY_BUFFER_SIZE)
                                    while (offset < source.size) {
                                        currentCoroutineContext().ensureActive()
                                        val count = source.read(
                                            offset,
                                            buffer,
                                            (source.size - offset).coerceAtMost(buffer.size.toLong()).toInt(),
                                        )
                                        if (count <= 0) break
                                        if (offset > maxBytes - count.toLong()) return@runSuspendCatching false
                                        output.write(buffer, 0, count)
                                        offset += count
                                    }
                                    offset == source.size
                                }
                            }
                        } finally {
                            cancelHandle?.dispose()
                        }
                    }
                }.getOrDefault(false)
                succeeded
            } finally {
                if (!succeeded) runCatching { dest.delete() }
            }
        }

    override suspend fun loadFolderCover(
        folderPath: String,
        candidateNames: List<String>,
        maxBytes: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (candidateNames.isEmpty() || maxBytes <= 0) return@withContext null
        val trimmedDir = folderPath.trim('/', '\\')
        client().use { smb ->
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) smb.abort()
            }
            try {
                for (cand in candidateNames) {
                    currentCoroutineContext().ensureActive()
                    val childPath = if (trimmedDir.isEmpty()) cand else "$trimmedDir/$cand"
                    val bytes = readSmbBytesBounded(smb, childPath, maxBytes)
                    if (bytes != null) return@withContext bytes
                }
                null
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    /** 仅对明确不存在/无权限/超限返回 null；连接超时与传输异常向上抛出，避免误写入 24h 封面负缓存。 */
    private suspend fun readSmbBytesBounded(smb: AndroidSmbClient, path: String, maxBytes: Int): ByteArray? =
        try {
            smb.openRead(path).use { source ->
                if (source.size !in 1L..maxBytes.toLong()) return null
                val out = ByteArrayOutputStream(source.size.toInt().coerceAtMost(256 * 1024))
                val buffer = ByteArray(IO_BUFFER_BYTES)
                var offset = 0L
                while (offset < source.size) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(
                        offset,
                        buffer,
                        (source.size - offset).coerceAtMost(buffer.size.toLong()).toInt(),
                    )
                    if (count <= 0) return null
                    if (offset > maxBytes.toLong() - count.toLong()) return null
                    out.write(buffer, 0, count)
                    offset += count
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (api: SMBApiException) {
            if (isDefinitiveSmbMissing(api)) null else throw api
        }

    private fun isDefinitiveSmbMissing(api: SMBApiException): Boolean {
        val st = api.status
        return st == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
            st == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND ||
            st == NtStatus.STATUS_NO_SUCH_FILE ||
            st == NtStatus.STATUS_ACCESS_DENIED
    }

    override fun close() = Unit

    private companion object {
        const val MAX_TEXT_FILE_BYTES = 8L * 1024L * 1024L
        const val IO_BUFFER_BYTES = 64 * 1024
        const val DEFAULT_COPY_BUFFER_SIZE = 64 * 1024
    }
}
