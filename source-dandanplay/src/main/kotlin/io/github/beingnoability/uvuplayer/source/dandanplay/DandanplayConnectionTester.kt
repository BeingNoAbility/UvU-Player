package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionErrorKind
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import kotlin.time.TimeSource

internal const val DANDANPLAY_TEST_CONNECTION_TIMEOUT_MS: Long = 8_000L
private const val DANDANPLAY_TEST_BODY_LIMIT_BYTES: Int = 64 * 1024
private const val DANDANPLAY_TEST_CHUNK_BYTES: Int = 8 * 1024

internal data class DandanplayConnectionProbeSpec(
    val isGatewayMode: Boolean,
    val baseUrl: String,
    val bearerKey: String = "",
    val appId: String = "",
    val appSecret: String = "",
    val draftInsecureOrigins: Set<String> = emptySet(),
    val activeInsecureOrigins: Set<String> = emptySet(),
)

/**
 * 弹弹play / cfdanban 声明式草稿连通性探测：
 * - 独立于实时 `config` 与 `DandanplaySourceCircuitGate`，绝不污染熔断器与现网配置；
 * - 强制 8 秒硬超时与 `followRedirects = false`，草稿临时自签原点在 `finally` 恒调 `evictInsecureOrigin`；
 * - 所有失败文案脱敏，绝不回显 API Key / AppSecret。
 */
internal object DandanplayConnectionTester {
    suspend fun test(
        runtime: SourceRuntimeContext,
        spec: DandanplayConnectionProbeSpec,
        timeoutMs: Long = DANDANPLAY_TEST_CONNECTION_TIMEOUT_MS,
    ): SourceConnectionTestResult {
        val tempOrigins = spec.draftInsecureOrigins.filterNot { candidate ->
            isSameOriginAuthority(candidate, spec.activeInsecureOrigins)
        }
        val secretsToRedact = listOf(spec.bearerKey, spec.appSecret).filter { it.isNotBlank() }
        val client = runtime.httpClient(
            insecureOriginUrls = spec.draftInsecureOrigins,
            followRedirects = false,
            proxyOverride = runtime.sharedProxyUrlFlow.value.takeIf { it.isNotBlank() },
        )
        val mark = TimeSource.Monotonic.markNow()
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                if (spec.isGatewayMode) {
                    probeGatewayHead(client, spec.baseUrl, spec.bearerKey, mark)
                } else {
                    probeDirectSearch(client, spec.baseUrl, spec.appId, spec.appSecret, mark)
                }
            }
            result ?: SourceConnectionTestResult.Failure(
                message = LocalizedText(
                    en = "Connection timed out.",
                    zh = "连接超时，请检查网络、代理或地址。",
                ),
                kind = SourceConnectionErrorKind.TIMEOUT,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            classifyException(err, secretsToRedact)
        } finally {
            for (origin in tempOrigins) {
                runtime.evictInsecureOrigin(origin)
            }
        }
    }

    private suspend fun probeGatewayHead(
        client: HttpClient,
        baseUrl: String,
        bearerKey: String,
        mark: TimeSource.Monotonic.ValueTimeMark,
    ): SourceConnectionTestResult = client.prepareRequest(baseUrl) {
        method = HttpMethod.Head
        header(HttpHeaders.Authorization, "Bearer $bearerKey")
        header(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
    }.execute { response ->
        val status = response.status.value
        response.bodyAsChannel().cancel(null)
        classifyGatewayStatus(status, mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L))
    }

    private suspend fun probeDirectSearch(
        client: HttpClient,
        baseUrl: String,
        appId: String,
        appSecret: String,
        mark: TimeSource.Monotonic.ValueTimeMark,
    ): SourceConnectionTestResult {
        val path = "/api/v2/search/anime"
        val url = "$baseUrl$path?keyword=test"
        return client.prepareRequest(url) {
            method = HttpMethod.Get
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            header(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
            if (appId.isNotBlank() && appSecret.isNotBlank()) {
                val ts = currentTimeMillis() / 1000
                header("X-AppId", appId)
                header("X-Timestamp", ts.toString())
                header("X-Signature", dandanplaySignature(appId, ts, path, appSecret))
            }
        }.execute { response ->
            val status = response.status.value
            if (status == 200) {
                drainBounded(response.bodyAsChannel(), DANDANPLAY_TEST_BODY_LIMIT_BYTES)
                SourceConnectionTestResult.Success(
                    message = LocalizedText(
                        en = "Connected to Dandanplay server",
                        zh = "弹弹play 服务器连接成功",
                    ),
                    latencyMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L),
                )
            } else {
                response.bodyAsChannel().cancel(null)
                classifyDirectStatus(status)
            }
        }
    }

    internal fun classifyGatewayStatus(status: Int, latencyMs: Long): SourceConnectionTestResult = when (status) {
        204, 200 -> SourceConnectionTestResult.Success(
            message = LocalizedText(
                en = "Connected to Dandanplay gateway",
                zh = "弹弹play 网关连接成功",
            ),
            latencyMs = latencyMs,
        )
        401 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Gateway authentication failed (HTTP 401). Check your API key.",
                zh = "网关鉴权失败（HTTP 401），请检查网关 API Key。",
            ),
            kind = SourceConnectionErrorKind.AUTH_FAILED,
        )
        403 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Gateway access denied (HTTP 403).",
                zh = "网关拒绝访问（HTTP 403）。",
            ),
            kind = SourceConnectionErrorKind.AUTH_FAILED,
        )
        429 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Gateway rate-limited (HTTP 429). Try again later.",
                zh = "网关请求过于频繁（HTTP 429），请稍后重试。",
            ),
            kind = SourceConnectionErrorKind.RATE_LIMITED,
        )
        503 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Gateway unavailable (HTTP 503): missing or unconfigured upstream key.",
                zh = "网关不可用（HTTP 503）：上游密钥未配置或不可用。",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
        in 300..399 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Unexpected redirect (HTTP $status). Check the gateway URL.",
                zh = "收到非预期重定向（HTTP $status），请检查网关地址。",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
        else -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Gateway returned HTTP $status.",
                zh = "网关返回异常状态码 HTTP $status。",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
    }

    internal fun classifyDirectStatus(status: Int): SourceConnectionTestResult = when (status) {
        401, 403 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Authentication failed (HTTP $status). Check AppId and AppSecret.",
                zh = "鉴权失败（HTTP $status），请检查 AppId 与 AppSecret。",
            ),
            kind = SourceConnectionErrorKind.AUTH_FAILED,
        )
        429 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Rate-limited (HTTP 429). Try again later.",
                zh = "请求过于频繁（HTTP 429），请稍后重试。",
            ),
            kind = SourceConnectionErrorKind.RATE_LIMITED,
        )
        in 300..399 -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Unexpected redirect (HTTP $status). Check server URL.",
                zh = "收到非预期重定向（HTTP $status），请检查服务器地址。",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
        else -> SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Server returned HTTP $status.",
                zh = "服务器返回异常状态码 HTTP $status。",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
    }

    private fun classifyException(
        err: Throwable,
        secretsToRedact: List<String>,
    ): SourceConnectionTestResult.Failure {
        val chain = generateSequence(err) { it.cause }.take(12).toList()
        val isTls = chain.any { it is SSLException || it is CertPathValidatorException || it is CertificateException }
        if (isTls) {
            return SourceConnectionTestResult.Failure(
                message = LocalizedText(
                    en = "TLS/SSL certificate verification failed.",
                    zh = "TLS/SSL 证书校验失败，请检查证书或自签选项。",
                ),
                kind = SourceConnectionErrorKind.TLS_ERROR,
            )
        }
        val isTimeout = chain.any {
            it is HttpRequestTimeoutException ||
                it is ConnectTimeoutException ||
                it is TimeoutCancellationException ||
                it is java.net.SocketTimeoutException
        }
        if (isTimeout) {
            return SourceConnectionTestResult.Failure(
                message = LocalizedText(
                    en = "Connection timed out.",
                    zh = "连接超时，请检查网络、代理或地址。",
                ),
                kind = SourceConnectionErrorKind.TIMEOUT,
            )
        }
        val detail = redactSecretDetail(err.message ?: err.javaClass.simpleName, secretsToRedact)
        return SourceConnectionTestResult.Failure(
            message = LocalizedText(
                en = "Network error: $detail",
                zh = "网络错误：$detail",
            ),
            kind = SourceConnectionErrorKind.NETWORK,
        )
    }

    internal fun redactSecretDetail(raw: String, secrets: List<String>): String {
        var sanitized = raw
        for (secret in secrets) {
            if (secret.isNotBlank()) {
                sanitized = sanitized.replace(secret, "<redacted>")
            }
        }
        sanitized = sanitized
            .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\r\\n\\s]+"), "$1<redacted>")
            .replace(Regex("(?i)((?:x-api-key|api[_-]?key|appsecret|token|password|signature)\\s*[:=]\\s*)[^\\s,;&#\"']+"), "$1<redacted>")
            .replace(Regex("\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\\b"), "<redacted>")
            .trim()
        return sanitized.ifEmpty { "connection failed" }.take(160)
    }

    private suspend fun drainBounded(channel: ByteReadChannel, maxBytes: Int) {
        try {
            val buf = ByteArray(DANDANPLAY_TEST_CHUNK_BYTES)
            var total = 0
            while (total < maxBytes) {
                val read = channel.readAvailable(buf, 0, minOf(buf.size, maxBytes - total))
                if (read <= 0) break
                total += read
            }
        } finally {
            channel.cancel(null)
        }
    }

    private fun isSameOriginAuthority(url: String, existingUrls: Set<String>): Boolean {
        if (existingUrls.isEmpty()) return false
        val target = parseAuthorityTriple(url)
        return existingUrls.any { other ->
            val otherAuth = parseAuthorityTriple(other)
            if (target != null && otherAuth != null) target == otherAuth else url == other
        }
    }

    private fun parseAuthorityTriple(raw: String): Triple<String, String, Int>? {
        val parsed = runCatching { Url(raw.trim()) }.getOrNull() ?: return null
        val host = parsed.host.lowercase()
        if (host.isBlank()) return null
        return Triple(parsed.protocol.name.lowercase(), host, parsed.port)
    }
}
