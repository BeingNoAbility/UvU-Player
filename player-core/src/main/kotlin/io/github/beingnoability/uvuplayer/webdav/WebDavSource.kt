package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTarget
import io.github.beingnoability.uvuplayer.util.Crypto
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.File

class WebDavSource(
    private val conn: WebDavConnection,
    private val httpClient: HttpClient = createHttpClient(conn.baseUrl, conn.allowInsecureTls),
    private val cpuDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : MediaSource {

    init {
        require(!conn.credentialUnavailable) { "WebDAV credentials unavailable; please re-add the connection" }
    }

    override val kind: MediaSourceKind = MediaSourceKind.WEBDAV
    override val displayName: String = conn.name

    private val client = WebDavClient(
        httpClient = httpClient,
        baseUrl = conn.baseUrl,
        username = conn.username,
        password = conn.password,
        cpuDispatcher = cpuDispatcher,
        customHeaders = conn.customHeaders,
    )

    override suspend fun listFolder(path: String): List<MediaEntry> =
        client.listDirectory(path)

    suspend fun searchFiles(
        keyword: String,
        startPath: String,
        depthLimit: Int,
        searchTargets: Set<WebDavSearchTarget> = WebDavSearchTarget.DEFAULT,
        timeoutSeconds: Int = WebDavSettingsStore.DEFAULT_SEARCH_TIMEOUT_SECONDS,
        requestIntervalMs: Int = WebDavSettingsStore.DEFAULT_SEARCH_REQUEST_INTERVAL_MS,
        onProgress: ((searched: Int, found: Int) -> Unit)? = null,
        onResultFound: ((WebDavSearchResult) -> Unit)? = null,
        onStopRequested: (() -> Boolean)? = null,
    ): List<WebDavSearchResult> = client.searchFiles(
        keyword = keyword,
        startPath = startPath,
        depthLimit = depthLimit,
        searchTargets = searchTargets,
        timeoutSeconds = timeoutSeconds,
        requestIntervalMs = requestIntervalMs,
        connectionId = conn.id,
        onProgress = onProgress,
        onResultFound = onResultFound,
        onStopRequested = onStopRequested,
    )

    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia =
        PlayableMedia(
            url = client.resolvePlayUrl(entry.path),
            headers = client.playHeaders(),
            title = entry.name,
            sourceKind = MediaSourceKind.WEBDAV,
            mediaKey = MediaKeys.webDav(conn.id, entry.path),
            fileSizeBytes = entry.size.takeIf { it > 0L },
        )

    override suspend fun testConnection(): Boolean = client.ping()

    suspend fun testConnectionDetailed(): ConnectionTestResult = client.pingDetailed()

    override suspend fun listFolderAll(path: String): List<MediaEntry> =
        client.listDirectoryAll(path)

    override suspend fun readTextFile(path: String): String? = client.fetchText(path)

    override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean =
        client.downloadTo(path, dest, maxBytes)

    override suspend fun deleteFile(path: String): Boolean = client.delete(path)

    override suspend fun loadFolderCover(
        folderPath: String,
        candidateNames: List<String>,
        maxBytes: Int,
    ): ByteArray? {
        if (candidateNames.isEmpty() || maxBytes <= 0) return null
        val trimmedBase = folderPath.trimEnd('/')
        for (cand in candidateNames) {
            val childPath = if (trimmedBase.isEmpty()) "/$cand" else "$trimmedBase/$cand"
            val bytes = client.fetchBytesBounded(childPath, maxBytes)
            if (bytes != null) return bytes
        }
        return null
    }

    override fun close() {
        // 共享 HttpClient，不在此关闭
    }
}

fun webDavCredentialsToken(connection: WebDavConnection): String =
    Crypto.sha256Base64(connection.username + Char.MIN_VALUE + connection.password)
