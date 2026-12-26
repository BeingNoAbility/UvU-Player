package io.github.beingnoability.uvuplayer.backup.webdav

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.core.network.HttpDigestCredentials
import io.github.beingnoability.uvuplayer.core.network.HttpDigestSession
import io.github.beingnoability.uvuplayer.core.network.NegotiatedAuthScheme
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.SocketTimeoutException
import java.security.cert.CertPathValidatorException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

const val MAX_SYNC_ARCHIVE_BYTES: Int = 8 * 1024 * 1024
const val SYNC_REQUEST_TIMEOUT_MS: Long = 20_000L
private const val MAX_PULL_REDIRECT_HOPS: Int = 3
private const val MAX_DIGEST_RETRIES: Int = 1
private const val MAX_PROPFIND_META_BYTES: Int = 256 * 1024

private val PROPFIND_DEPTH_ZERO_BODY = """<?xml version="1.0" encoding="utf-8" ?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getetag/><D:getlastmodified/><D:getcontentlength/></D:prop></D:propfind>"""

enum class SyncErrorKind {
    AUTH_FAILED,
    TLS_UNTRUSTED,
    TIMEOUT,
    NOT_FOUND,
    REDIRECT_REJECTED,
    REDIRECT_DOWNGRADE,
    SIZE_LIMIT_EXCEEDED,
    INVALID_PAYLOAD,
    HTTP_ERROR,
    NETWORK_ERROR,
}

class WebDavSyncException(
    val kind: SyncErrorKind,
    override val message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

data class RemoteSyncMetadata(
    val etag: String,
    val lastModifiedMs: Long?,
    val contentLength: Long?,
)

sealed interface SyncConnectionTestResult {
    data class Reachable(val directoryExists: Boolean) : SyncConnectionTestResult
    data class AuthFailed(val detail: String = "") : SyncConnectionTestResult
    data class TlsUntrusted(val detail: String = "") : SyncConnectionTestResult
    data class Timeout(val detail: String = "") : SyncConnectionTestResult
    data class RedirectRejected(val statusCode: Int) : SyncConnectionTestResult
    data class NetworkError(val detail: String = "") : SyncConnectionTestResult
}

sealed interface SyncPushResult {
    data class Success(val remoteEtag: String, val bytesUploaded: Int, val pushedAtMs: Long) : SyncPushResult
    data class Conflict(val remote: RemoteSyncMetadata) : SyncPushResult
    data class Error(val kind: SyncErrorKind, val message: String, val httpStatus: Int? = null) : SyncPushResult
}

data class SyncPullPayload(
    val archiveBytes: ByteArray,
    val etag: String,
    val lastModifiedMs: Long?,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SyncPullPayload && archiveBytes.contentEquals(other.archiveBytes) &&
            etag == other.etag && lastModifiedMs == other.lastModifiedMs)

    override fun hashCode(): Int =
        31 * (31 * archiveBytes.contentHashCode() + etag.hashCode()) + (lastModifiedMs?.hashCode() ?: 0)
}

/**
 * App 独立加密备份同步专用 WebDAV 传输客户端（与只读媒体源包彻底物理隔离）：
 * - 始终 `followRedirects = false`，仅对本同步端点 origin 生效自签 TLS；
 * - 推/拉硬上限 `8 MiB`，单请求超时 `20s`；
 * - `PUT` / `MKCOL` 遇任意 `3xx` 立即 fail-fast，严禁跨源或重定向重放凭据；
 * - 401 Digest / Basic 仅在严格同源条件下重试 `<= 1` 次；
 * - `GET` 拉取受控跟随最多 3 跳，跨源自动剥离 `Authorization`，严禁 `HTTPS -> HTTP` 降级。
 */
class WebDavBackupSyncClient(
    config: WebDavSyncConfig,
    allowCleartext: Boolean = true,
    private val httpClientFactory: (baseUrl: String, allowInsecureTls: Boolean) -> HttpClient = ::defaultSyncHttpClient,
    private val onCloseEvictOrigin: ((String) -> Unit)? = null,
    private val requestTimeoutMs: Long = SYNC_REQUEST_TIMEOUT_MS,
) : Closeable {

    private val validated: SyncTargetValidation = validateAndNormalizeSyncTarget(
        baseUrl = config.baseUrl,
        remoteDirectory = config.remoteDirectory,
        remoteFileName = config.remoteFileName,
        allowCleartext = allowCleartext,
    ).also { check -> require(check.isValid) { check.errorMessage ?: "Invalid WebDAV sync target" } }

    private val normalizedBaseUrl: String = requireNotNull(validated.normalizedBaseUrl)
    private val directorySegments: List<String> = validated.directorySegments
    private val normalizedFileName: String = requireNotNull(validated.normalizedFileName)
    private val allowInsecureTls: Boolean =
        config.allowInsecureTls && normalizedBaseUrl.startsWith("https://", ignoreCase = true)
    private val digestSession: HttpDigestSession? =
        if (config.username.isNotEmpty()) HttpDigestSession(HttpDigestCredentials(config.username, config.password)) else null
    private val httpClient: HttpClient by lazy { httpClientFactory(normalizedBaseUrl, allowInsecureTls) }

    internal val targetDirectoryUrl: String = buildDirectoryUrl(normalizedBaseUrl, directorySegments)
    internal val targetFileUrl: String = buildFileUrl(normalizedBaseUrl, directorySegments, normalizedFileName)

    /** 仅发送只读 `PROPFIND Depth:0` 探测目标，绝不创建目录或写入任何文件。 */
    suspend fun testTarget(): SyncConnectionTestResult = try {
        val dirStatus = executeSingleOrigin(targetDirectoryUrl, HttpMethod("PROPFIND"), ::configurePropfindDepthZero) {
            it.status.value
        }
        when {
            dirStatus in 200..299 -> SyncConnectionTestResult.Reachable(directoryExists = true)
            dirStatus == 401 || dirStatus == 403 -> SyncConnectionTestResult.AuthFailed("HTTP $dirStatus")
            dirStatus in 300..399 -> SyncConnectionTestResult.RedirectRejected(dirStatus)
            (dirStatus == 404 || dirStatus == 409) && directorySegments.isNotEmpty() -> {
                val rootStatus = executeSingleOrigin("$normalizedBaseUrl/", HttpMethod("PROPFIND"), ::configurePropfindDepthZero) {
                    it.status.value
                }
                when {
                    rootStatus in 200..299 -> SyncConnectionTestResult.Reachable(directoryExists = false)
                    rootStatus == 401 || rootStatus == 403 -> SyncConnectionTestResult.AuthFailed("HTTP $rootStatus")
                    rootStatus in 300..399 -> SyncConnectionTestResult.RedirectRejected(rootStatus)
                    else -> SyncConnectionTestResult.NetworkError("HTTP $rootStatus")
                }
            }
            else -> SyncConnectionTestResult.NetworkError("HTTP $dirStatus")
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        SyncConnectionTestResult.Timeout(redactSensitiveText(timeout.message.orEmpty()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        classifyTestError(error)
    }

    /** 通过 `HEAD`（遇 405/501 回退 `PROPFIND Depth:0`）读取远端快照 ETag / 修改时间 / 大小；不存在返回 `null`。 */
    suspend fun probeRemoteSnapshot(): RemoteSyncMetadata? {
        val (status, meta) = executeSingleOrigin(targetFileUrl, HttpMethod.Head) { resp ->
            val code = resp.status.value
            val parsed = if (code in 200..299) {
                RemoteSyncMetadata(
                    etag = resp.headers[HttpHeaders.ETag]?.trim().orEmpty(),
                    lastModifiedMs = parseHttpDateMs(resp.headers[HttpHeaders.LastModified]),
                    contentLength = resp.headers[HttpHeaders.ContentLength]?.toLongOrNull(),
                )
            } else {
                null
            }
            code to parsed
        }
        return when {
            status in 200..299 -> meta
            status == 404 || status == 410 -> null
            status == 405 || status == 501 -> probeRemoteSnapshotViaPropfind()
            status == 401 || status == 403 ->
                throw WebDavSyncException(SyncErrorKind.AUTH_FAILED, "Authentication failed (HTTP $status)", status)
            status in 300..399 ->
                throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect rejected on HEAD (HTTP $status)", status)
            else ->
                throw WebDavSyncException(SyncErrorKind.HTTP_ERROR, "Probe failed with HTTP $status", status)
        }
    }

    /**
     * 推送加密快照（`<= 8 MiB`）：
     * - 先探测远端快照检测 ETag 冲突（无 `allowOverwrite` 时绝不静默覆盖）；
     * - 目录 404 时逐段 `MKCOL`（`201` 与 RFC 4918 `405` 均视成功）；
     * - `MKCOL` 与 `PUT` 遇任意 `3xx` 立即 fail-fast，严禁跨重定向重放凭据或载荷。
     */
    suspend fun pushSnapshot(
        archiveBytes: ByteArray,
        expectedEtag: String?,
        allowOverwrite: Boolean,
    ): SyncPushResult {
        if (archiveBytes.isEmpty()) {
            return SyncPushResult.Error(SyncErrorKind.INVALID_PAYLOAD, "Backup archive payload is empty")
        }
        if (archiveBytes.size > MAX_SYNC_ARCHIVE_BYTES) {
            return SyncPushResult.Error(
                SyncErrorKind.SIZE_LIMIT_EXCEEDED,
                "Backup archive exceeds ${MAX_SYNC_ARCHIVE_BYTES / (1024 * 1024)} MiB sync limit",
            )
        }
        return try {
            val existingRemote = probeRemoteSnapshot()
            if (!allowOverwrite && existingRemote != null) {
                val matchesExpected = !expectedEtag.isNullOrBlank() &&
                    existingRemote.etag.isNotBlank() &&
                    etagsMatch(expectedEtag, existingRemote.etag)
                if (!matchesExpected) return SyncPushResult.Conflict(existingRemote)
            }

            ensureRemoteDirectoryExists()

            val (putStatus, putEtag) = executeSingleOrigin(
                url = targetFileUrl,
                httpMethod = HttpMethod.Put,
                configure = { setBody(ByteArrayContent(archiveBytes, ContentType.Application.OctetStream)) },
            ) { resp ->
                val status = resp.status.value
                // CRITICAL: NEVER follow or replay PUT across ANY 3xx redirect
                if (status in 300..399) {
                    throw WebDavSyncException(
                        SyncErrorKind.REDIRECT_REJECTED,
                        "Redirect rejected on PUT (HTTP $status)",
                        httpStatus = status,
                    )
                }
                status to resp.headers[HttpHeaders.ETag]?.trim().orEmpty()
            }

            when {
                putStatus in 200..299 -> {
                    val resolvedEtag = putEtag.ifBlank {
                        runSuspendCatching { probeRemoteSnapshot()?.etag.orEmpty() }.getOrDefault("")
                    }
                    SyncPushResult.Success(resolvedEtag, archiveBytes.size, System.currentTimeMillis())
                }
                putStatus == 412 -> {
                    val current = runSuspendCatching { probeRemoteSnapshot() }.getOrNull()
                        ?: RemoteSyncMetadata("", null, null)
                    SyncPushResult.Conflict(current)
                }
                putStatus == 401 || putStatus == 403 ->
                    SyncPushResult.Error(SyncErrorKind.AUTH_FAILED, "Authentication failed (HTTP $putStatus)", putStatus)
                else ->
                    SyncPushResult.Error(SyncErrorKind.HTTP_ERROR, "Upload failed with HTTP $putStatus", putStatus)
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            SyncPushResult.Error(SyncErrorKind.TIMEOUT, redactSensitiveText(timeout.message ?: "Request timed out"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (syncError: WebDavSyncException) {
            SyncPushResult.Error(syncError.kind, redactSensitiveText(syncError.message), syncError.httpStatus)
        } catch (error: Throwable) {
            val classified = classifySyncException(error)
            SyncPushResult.Error(classified.kind, redactSensitiveText(classified.message), classified.httpStatus)
        }
    }

    /**
     * 受控流式 `GET` 拉取加密快照（硬限 `<= 8 MiB`）：
     * 最多跟随 3 跳重定向；严禁 `HTTPS -> HTTP` 降级；跨源重定向剥离 `Authorization` 且禁认证重试。
     */
    suspend fun pullSnapshot(): SyncPullPayload {
        var currentUrl = targetFileUrl
        var redirectsFollowed = 0
        var authRetriesForHop = 0
        var explicitAuthOverride: String? = null
        val visitedUrls = mutableSetOf(currentUrl)

        try {
            while (true) {
                val sameOrigin = syncUrlsHaveSameOrigin(normalizedBaseUrl, currentUrl)
                val effectiveAuth = computeAuthHeader(currentUrl, HttpMethod.Get, sameOrigin, explicitAuthOverride)
                explicitAuthOverride = null

                when (val step = executePullStep(currentUrl, sameOrigin, effectiveAuth, redirectsFollowed, authRetriesForHop, visitedUrls)) {
                    is PullStepOutcome.Payload -> return step.payload
                    is PullStepOutcome.Redirect -> {
                        currentUrl = step.nextUrl
                        redirectsFollowed++
                        authRetriesForHop = 0
                    }
                    is PullStepOutcome.RetryAuth -> {
                        explicitAuthOverride = step.authHeader
                        authRetriesForHop++
                    }
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw WebDavSyncException(SyncErrorKind.TIMEOUT, redactSensitiveText(timeout.message ?: "Request timed out"), cause = timeout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (syncError: WebDavSyncException) {
            throw syncError
        } catch (error: Throwable) {
            throw classifySyncException(error)
        }
    }

    override fun close() {
        onCloseEvictOrigin?.invoke(normalizedBaseUrl)
    }

    private sealed interface PullStepOutcome {
        data class Payload(val payload: SyncPullPayload) : PullStepOutcome
        data class Redirect(val nextUrl: String) : PullStepOutcome
        data class RetryAuth(val authHeader: String) : PullStepOutcome
    }

    private suspend fun executePullStep(
        currentUrl: String,
        sameOrigin: Boolean,
        effectiveAuth: String,
        redirectsFollowed: Int,
        authRetriesForHop: Int,
        visitedUrls: MutableSet<String>,
    ): PullStepOutcome = withTimeout(requestTimeoutMs) {
        httpClient.prepareRequest(currentUrl) {
            method = HttpMethod.Get
            if (sameOrigin && effectiveAuth.isNotEmpty()) header(HttpHeaders.Authorization, effectiveAuth)
        }.execute { resp ->
            val status = resp.status.value
            if (status in 300..399) {
                val location = resp.headers[HttpHeaders.Location]
                    ?: throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect missing Location header", status)
                val resolved = resolveSyncRedirectUrl(currentUrl, location)
                if (redirectsFollowed >= MAX_PULL_REDIRECT_HOPS || !visitedUrls.add(resolved)) {
                    throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Too many or cyclic redirects", status)
                }
                runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                return@execute PullStepOutcome.Redirect(resolved)
            }
            if (status == 401 && sameOrigin && digestSession != null && authRetriesForHop < MAX_DIGEST_RETRIES) {
                val retryHeader = negotiateAuthRetryHeader(resp, HttpMethod.Get, currentUrl, effectiveAuth)
                if (retryHeader != null) {
                    runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                    return@execute PullStepOutcome.RetryAuth(retryHeader)
                }
            }
            PullStepOutcome.Payload(readPullPayloadOrThrow(resp))
        }
    }

    private suspend fun readPullPayloadOrThrow(resp: HttpResponse): SyncPullPayload {
        val status = resp.status.value
        return when {
            status in 200..299 -> {
                val contentLength = resp.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (contentLength != null && contentLength > MAX_SYNC_ARCHIVE_BYTES.toLong()) {
                    runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                    throw WebDavSyncException(
                        SyncErrorKind.SIZE_LIMIT_EXCEEDED,
                        "Remote snapshot exceeds ${MAX_SYNC_ARCHIVE_BYTES / (1024 * 1024)} MiB limit",
                        status,
                    )
                }
                val bytes = readBoundedBytes(resp.bodyAsChannel(), MAX_SYNC_ARCHIVE_BYTES)
                if (bytes.isEmpty()) {
                    throw WebDavSyncException(SyncErrorKind.INVALID_PAYLOAD, "Remote backup archive is empty", status)
                }
                SyncPullPayload(
                    archiveBytes = bytes,
                    etag = resp.headers[HttpHeaders.ETag]?.trim().orEmpty(),
                    lastModifiedMs = parseHttpDateMs(resp.headers[HttpHeaders.LastModified]),
                )
            }
            status == 404 || status == 410 ->
                throw WebDavSyncException(SyncErrorKind.NOT_FOUND, "Remote backup snapshot not found (HTTP $status)", status)
            status == 401 || status == 403 ->
                throw WebDavSyncException(SyncErrorKind.AUTH_FAILED, "Authentication failed (HTTP $status)", status)
            else ->
                throw WebDavSyncException(SyncErrorKind.HTTP_ERROR, "Download failed with HTTP $status", status)
        }
    }

    private suspend fun probeRemoteSnapshotViaPropfind(): RemoteSyncMetadata? {
        val (status, body) = executeSingleOrigin(targetFileUrl, HttpMethod("PROPFIND"), ::configurePropfindDepthZero) { resp ->
            val code = resp.status.value
            val text = if (code in 200..299) {
                readBoundedBytes(resp.bodyAsChannel(), MAX_PROPFIND_META_BYTES).decodeToString()
            } else {
                runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                ""
            }
            code to text
        }
        return when {
            status in 200..299 -> parsePropfindMetadata(body)
            status == 404 || status == 410 -> null
            status == 401 || status == 403 ->
                throw WebDavSyncException(SyncErrorKind.AUTH_FAILED, "Authentication failed (HTTP $status)", status)
            status in 300..399 ->
                throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect rejected on PROPFIND (HTTP $status)", status)
            else ->
                throw WebDavSyncException(SyncErrorKind.HTTP_ERROR, "PROPFIND failed with HTTP $status", status)
        }
    }

    private suspend fun ensureRemoteDirectoryExists() {
        if (directorySegments.isEmpty()) return
        val probeStatus = executeSingleOrigin(targetDirectoryUrl, HttpMethod("PROPFIND"), ::configurePropfindDepthZero) {
            it.status.value
        }
        when {
            probeStatus in 200..299 -> return
            probeStatus in 300..399 ->
                throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect rejected on dir check (HTTP $probeStatus)", probeStatus)
            probeStatus == 401 || probeStatus == 403 ->
                throw WebDavSyncException(SyncErrorKind.AUTH_FAILED, "Authentication failed (HTTP $probeStatus)", probeStatus)
            probeStatus != 404 && probeStatus != 409 ->
                throw WebDavSyncException(SyncErrorKind.HTTP_ERROR, "Directory check failed (HTTP $probeStatus)", probeStatus)
        }

        for (depth in 1..directorySegments.size) {
            val segUrl = buildDirectoryUrl(normalizedBaseUrl, directorySegments.subList(0, depth))
            val mkcolStatus = executeSingleOrigin(segUrl, HttpMethod("MKCOL")) { resp ->
                val status = resp.status.value
                // CRITICAL: NEVER follow or replay MKCOL across ANY 3xx redirect
                if (status in 300..399) {
                    throw WebDavSyncException(
                        SyncErrorKind.REDIRECT_REJECTED,
                        "Redirect rejected on MKCOL (HTTP $status)",
                        httpStatus = status,
                    )
                }
                status
            }
            // RFC 4918: 201 Created and 405 Method Not Allowed (already exists) are both valid success states
            if (mkcolStatus != 201 && mkcolStatus != 405 && mkcolStatus != 200 && mkcolStatus != 204) {
                val kind = if (mkcolStatus == 401 || mkcolStatus == 403) SyncErrorKind.AUTH_FAILED else SyncErrorKind.HTTP_ERROR
                throw WebDavSyncException(kind, "Failed to create sync directory (MKCOL HTTP $mkcolStatus)", mkcolStatus)
            }
        }
    }

    private suspend fun <T> executeSingleOrigin(
        url: String,
        httpMethod: HttpMethod,
        configure: HttpRequestBuilder.() -> Unit = {},
        block: suspend (HttpResponse) -> T,
    ): T {
        require(syncUrlsHaveSameOrigin(normalizedBaseUrl, url)) { "Refused non-same-origin WebDAV sync request" }
        var authRetries = 0
        var explicitAuthOverride: String? = null
        while (true) {
            val effectiveAuth = computeAuthHeader(url, httpMethod, sameOrigin = true, explicitAuthOverride)
            explicitAuthOverride = null
            var nextAuthRetry: String? = null
            val outcome = withTimeout(requestTimeoutMs) {
                httpClient.prepareRequest(url) {
                    method = httpMethod
                    if (effectiveAuth.isNotEmpty()) header(HttpHeaders.Authorization, effectiveAuth)
                    configure()
                }.execute { resp ->
                    if (resp.status.value == 401 && digestSession != null && authRetries < MAX_DIGEST_RETRIES) {
                        val retryHeader = negotiateAuthRetryHeader(resp, httpMethod, url, effectiveAuth)
                        if (retryHeader != null) {
                            nextAuthRetry = retryHeader
                            runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                            return@execute null
                        }
                    }
                    try {
                        BoxedSyncResult(block(resp))
                    } finally {
                        runSuspendCatching { resp.bodyAsChannel().cancel(null) }
                    }
                }
            }
            if (outcome != null) return outcome.value
            val retryAuth = nextAuthRetry ?: throw WebDavSyncException(SyncErrorKind.NETWORK_ERROR, "Unexpected empty response state")
            explicitAuthOverride = retryAuth
            authRetries++
        }
    }

    private fun computeAuthHeader(
        url: String,
        method: HttpMethod,
        sameOrigin: Boolean,
        explicitAuthOverride: String?,
    ): String {
        if (!sameOrigin || digestSession == null) return ""
        if (explicitAuthOverride != null) return explicitAuthOverride
        val requestTarget = HttpDigestSession.extractRequestTargetFromUrl(url)
        val isHttps = url.startsWith("https://", ignoreCase = true)
        return when {
            digestSession.hasChallenge() -> digestSession.buildAuthorizationHeader(method.value, requestTarget).orEmpty()
            digestSession.negotiatedScheme() == NegotiatedAuthScheme.BASIC -> digestSession.buildBasicAuthorizationHeader()
            isHttps -> digestSession.buildBasicAuthorizationHeader()
            else -> ""
        }
    }

    private fun negotiateAuthRetryHeader(
        resp: HttpResponse,
        method: HttpMethod,
        url: String,
        previousAuth: String,
    ): String? {
        val session = digestSession ?: return null
        val wwwAuthHeaders = resp.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty()
        val requestTarget = HttpDigestSession.extractRequestTargetFromUrl(url)
        val challenge = session.updateChallenge(wwwAuthHeaders)
        if (challenge != null) {
            val computed = session.buildAuthorizationHeader(method.value, requestTarget, challenge)
            return computed?.takeIf { challenge.stale || !previousAuth.startsWith("Digest ", ignoreCase = true) }
        }
        if (HttpDigestSession.hasBasicChallenge(wwwAuthHeaders) && !previousAuth.startsWith("Basic ", ignoreCase = true)) {
            session.markBasicNegotiated()
            return session.buildBasicAuthorizationHeader()
        }
        return null
    }

    private fun configurePropfindDepthZero(builder: HttpRequestBuilder) {
        builder.header("Depth", "0")
        builder.header(HttpHeaders.ContentType, "application/xml; charset=utf-8")
        builder.setBody(PROPFIND_DEPTH_ZERO_BODY)
    }

    private suspend fun readBoundedBytes(channel: ByteReadChannel, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(32 * 1024)
        val buf = ByteArray(32 * 1024)
        var total = 0
        try {
            while (true) {
                val read = channel.readAvailable(buf)
                if (read <= 0) break
                if (total > maxBytes - read) {
                    throw WebDavSyncException(
                        SyncErrorKind.SIZE_LIMIT_EXCEEDED,
                        "Response body exceeded ${maxBytes / (1024 * 1024)} MiB safety limit",
                    )
                }
                out.write(buf, 0, read)
                total += read
            }
        } finally {
            channel.cancel(null)
        }
        return out.toByteArray()
    }

    private fun classifyTestError(error: Throwable): SyncConnectionTestResult {
        val classified = classifySyncException(error)
        val msg = redactSensitiveText(classified.message)
        return when (classified.kind) {
            SyncErrorKind.AUTH_FAILED -> SyncConnectionTestResult.AuthFailed(msg)
            SyncErrorKind.TLS_UNTRUSTED -> SyncConnectionTestResult.TlsUntrusted(msg)
            SyncErrorKind.TIMEOUT -> SyncConnectionTestResult.Timeout(msg)
            SyncErrorKind.REDIRECT_REJECTED,
            SyncErrorKind.REDIRECT_DOWNGRADE -> SyncConnectionTestResult.RedirectRejected(classified.httpStatus ?: 302)
            else -> SyncConnectionTestResult.NetworkError(msg)
        }
    }

    private fun classifySyncException(error: Throwable): WebDavSyncException {
        if (error is WebDavSyncException) return error
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is SSLHandshakeException || cur is SSLPeerUnverifiedException ||
                cur is CertPathValidatorException || cur is SSLException
            ) {
                return WebDavSyncException(SyncErrorKind.TLS_UNTRUSTED, redactSensitiveText(cur.message ?: "Untrusted TLS certificate"), cause = error)
            }
            if (cur is SocketTimeoutException) {
                return WebDavSyncException(SyncErrorKind.TIMEOUT, redactSensitiveText(cur.message ?: "Connection timed out"), cause = error)
            }
            cur = cur.cause
            depth++
        }
        val msg = redactSensitiveText(error.message ?: error::class.simpleName.orEmpty())
        val lower = msg.lowercase(Locale.US)
        return when {
            "handshake" in lower || "certificate" in lower || "certpath" in lower || "ssl" in lower ->
                WebDavSyncException(SyncErrorKind.TLS_UNTRUSTED, msg, cause = error)
            "timeout" in lower || "timed out" in lower ->
                WebDavSyncException(SyncErrorKind.TIMEOUT, msg, cause = error)
            else -> WebDavSyncException(SyncErrorKind.NETWORK_ERROR, msg.take(180), cause = error)
        }
    }

    private class BoxedSyncResult<T>(val value: T)
}

private fun defaultSyncHttpClient(baseUrl: String, allowInsecureTls: Boolean): HttpClient =
    if (allowInsecureTls && baseUrl.startsWith("https://", ignoreCase = true)) {
        AppHttpTlsRuntime.createOriginScopedTlsClient(insecureOriginUrls = setOf(baseUrl), followRedirects = false)
    } else {
        AppHttpTlsRuntime.createStrictClient(followRedirects = false)
    }

internal fun syncUrlsHaveSameOrigin(urlA: String, urlB: String): Boolean {
    val parsedA = urlA.trim().toHttpUrlOrNull() ?: return false
    val parsedB = urlB.trim().toHttpUrlOrNull() ?: return false
    return parsedA.scheme.equals(parsedB.scheme, ignoreCase = true) &&
        normalizeSyncHost(parsedA.host) == normalizeSyncHost(parsedB.host) &&
        parsedA.port == parsedB.port
}

internal fun resolveSyncRedirectUrl(currentUrl: String, location: String): String {
    val current = currentUrl.trim().toHttpUrlOrNull()
        ?: throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Invalid current URL")
    val resolved = current.resolve(location.trim())
        ?: throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Invalid redirect Location URL")
    if (resolved.scheme != "http" && resolved.scheme != "https") {
        throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect to non-HTTP(S) scheme rejected")
    }
    if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) {
        throw WebDavSyncException(SyncErrorKind.REDIRECT_REJECTED, "Redirect containing userinfo rejected")
    }
    if (current.isHttps && !resolved.isHttps) {
        throw WebDavSyncException(SyncErrorKind.REDIRECT_DOWNGRADE, "HTTPS-to-HTTP redirect downgrade blocked")
    }
    return resolved.toString()
}

internal fun etagsMatch(expectedEtag: String, remoteEtag: String): Boolean {
    val a = expectedEtag.trim().removePrefix("W/").removePrefix("w/").trim().trim('"')
    val b = remoteEtag.trim().removePrefix("W/").removePrefix("w/").trim().trim('"')
    return a.isNotEmpty() && a == b
}

private fun buildDirectoryUrl(baseUrl: String, segments: List<String>): String =
    if (segments.isEmpty()) "${baseUrl.trimEnd('/')}/"
    else "${baseUrl.trimEnd('/')}/${segments.joinToString("/") { encodeSyncPathSegment(it) }}/"

private fun buildFileUrl(baseUrl: String, segments: List<String>, fileName: String): String =
    if (segments.isEmpty()) "${baseUrl.trimEnd('/')}/${encodeSyncPathSegment(fileName)}"
    else "${baseUrl.trimEnd('/')}/${segments.joinToString("/") { encodeSyncPathSegment(it) }}/${encodeSyncPathSegment(fileName)}"

private fun encodeSyncPathSegment(segment: String): String {
    val bytes = segment.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(bytes.size)
    for (byte in bytes) {
        val code = byte.toInt() and 0xFF
        val unreserved = (code in 'A'.code..'Z'.code) || (code in 'a'.code..'z'.code) ||
            (code in '0'.code..'9'.code) || code == '-'.code || code == '.'.code || code == '_'.code || code == '~'.code
        if (unreserved) sb.append(code.toChar()) else sb.append('%').append("%02X".format(Locale.US, code))
    }
    return sb.toString()
}

private fun parseHttpDateMs(raw: String?): Long? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { trimmed ->
        runCatching { ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
    }

private val ETAG_XML_REGEX = Regex("<(?:[A-Za-z0-9_-]+:)?getetag[^>]*>([^<]+)</(?:[A-Za-z0-9_-]+:)?getetag>", RegexOption.IGNORE_CASE)
private val LAST_MOD_XML_REGEX = Regex("<(?:[A-Za-z0-9_-]+:)?getlastmodified[^>]*>([^<]+)</(?:[A-Za-z0-9_-]+:)?getlastmodified>", RegexOption.IGNORE_CASE)
private val CONTENT_LEN_XML_REGEX = Regex("<(?:[A-Za-z0-9_-]+:)?getcontentlength[^>]*>([^<]+)</(?:[A-Za-z0-9_-]+:)?getcontentlength>", RegexOption.IGNORE_CASE)

private fun parsePropfindMetadata(xml: String): RemoteSyncMetadata = RemoteSyncMetadata(
    etag = ETAG_XML_REGEX.find(xml)?.groupValues?.getOrNull(1)?.trim()?.replace("&quot;", "\"").orEmpty(),
    lastModifiedMs = parseHttpDateMs(LAST_MOD_XML_REGEX.find(xml)?.groupValues?.getOrNull(1)),
    contentLength = CONTENT_LEN_XML_REGEX.find(xml)?.groupValues?.getOrNull(1)?.trim()?.toLongOrNull(),
)
