package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.TimeSource

/**
 * 获授权内置 Bangumi 网关（UnU-Gateway，源自提交 `dcb9329`，XOR-0x37 混淆配置）与中性短路由客户端。
 */
object BangumiGatewayConfig {
    private const val OBFUSCATED_API_BASE_URL_HEX =
        "5f434347440d18184259425056435240564e1907000506070705194f4e4d1855505a"
    private const val OBFUSCATED_IMAGE_BASE_URL_HEX =
        "5f434347440d18184259425056435240564e1907000506070705194f4e4d1855505a185e"

    private const val OBFUSCATED_GATEWAY_API_KEY_HEX =
        "455359564d405400420f01547550706f744343706604567b720462070755766f7a5973040558070e75726204727e7b59"
    private const val OBFUSCATED_GATEWAY_USER_AGENT_HEX =
        "6259621a675b564e5245180719051904171f505e435f42551954585a1840525e4e5859504d5259465e186259621a675b564e52451e"
    private val mask: Int get() = (0x3 shl 4) or 0x7

    fun apiBaseUrl(): String = decodeXorHex(OBFUSCATED_API_BASE_URL_HEX, mask)
    fun imageBaseUrl(): String = decodeXorHex(OBFUSCATED_IMAGE_BASE_URL_HEX, mask)
    fun apiKey(): String = decodeXorHex(OBFUSCATED_GATEWAY_API_KEY_HEX, mask)
    fun userAgent(): String = decodeXorHex(OBFUSCATED_GATEWAY_USER_AGENT_HEX, mask)

    private fun decodeXorHex(hex: String, mask: Int): String {
        val bytes = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            val hi = Character.digit(hex[i], 16)
            val lo = Character.digit(hex[i + 1], 16)
            bytes[i / 2] = (((hi shl 4) or lo) xor mask).toByte()
            i += 2
        }
        return bytes.decodeToString()
    }
}

/** 网关 HTTP 错误（携带状态码与可选 Retry-After），继承 [BangumiApiException]。 */
class BangumiGatewayHttpException(
    val statusCode: Int,
    val retryAfterSeconds: Long? = null,
) : BangumiApiException("Bangumi gateway HTTP $statusCode")

/**
 * 网关 JSON 请求进程级节流门与双独立熔断器：
 * 1) 严格区分 `pacingDeadline`（275ms 正常节流，仅短时 `delay`）与 `rateLimitDeadline`（HTTP 429 立即快速失败抛 `BangumiRateLimitException`，绝不挂起 30–60s）；
 * 2) `gatewayCircuitOpenUntil`：内置网关连续 2 次 5xx/超时/网络失败或 429(`retryAfter >= 15s`) 时开启 5 分钟回落至 OFFICIAL；
 * 3) `officialBridgeCooldownUntil`：网关下直连官方桥接（`/v0/subjects/{id}/subjects` 与 `type=6` 真人剧）一旦失败立即冷却 5 分钟，后续 0ms 跳过。
 */
object BangumiGatewayRequestGate {
    private val mutex = Mutex()
    private var pacingDeadline = 0L
    private var rateLimitDeadline = 0L
    private var consecutiveGatewayFailures = 0
    @Volatile
    private var gatewayCircuitOpenUntil = 0L
    @Volatile
    private var officialBridgeCooldownUntil = 0L

    private val monotonicOrigin = TimeSource.Monotonic.markNow()
    private var clock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }
    private var sleeper: suspend (Long) -> Unit = { delay(it) }

    suspend fun awaitRequestSlot() {
        while (true) {
            var rateLimitRemainingSec: Long? = null
            val waitMillis = mutex.withLock {
                val now = clock()
                val rlRem = rateLimitDeadline - now
                if (rlRem > 0L) {
                    rateLimitRemainingSec = ((rlRem + 999L) / 1_000L).coerceAtLeast(1L)
                    0L
                } else {
                    val remaining = (pacingDeadline - now).coerceAtLeast(0L)
                    if (remaining == 0L) {
                        pacingDeadline = now + REQUEST_INTERVAL_MS
                    }
                    remaining
                }
            }
            rateLimitRemainingSec?.let { throw BangumiRateLimitException(it) }
            if (waitMillis == 0L) return
            sleeper(waitMillis)
        }
    }

    suspend fun recordRateLimit(retryAfterSeconds: Long?) {
        val seconds = (retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS)
            .coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
        mutex.withLock {
            val now = clock()
            val deadline = now + seconds * 1_000L
            rateLimitDeadline = maxOf(rateLimitDeadline, deadline)
            if (seconds >= SEVERE_RATE_LIMIT_OPEN_CIRCUIT_SEC) {
                gatewayCircuitOpenUntil = maxOf(gatewayCircuitOpenUntil, now + CIRCUIT_OPEN_MS)
            }
        }
    }

    suspend fun recordGatewaySuccess() {
        mutex.withLock {
            consecutiveGatewayFailures = 0
        }
    }

    suspend fun recordGatewayFailure(): Boolean = mutex.withLock {
        val now = clock()
        consecutiveGatewayFailures++
        if (consecutiveGatewayFailures >= GATEWAY_CIRCUIT_FAILURE_THRESHOLD) {
            gatewayCircuitOpenUntil = maxOf(gatewayCircuitOpenUntil, now + CIRCUIT_OPEN_MS)
            consecutiveGatewayFailures = 0
            true
        } else {
            false
        }
    }

    fun isGatewayCircuitOpen(): Boolean = clock() < gatewayCircuitOpenUntil

    suspend fun recordOfficialBridgeFailure() {
        mutex.withLock {
            val now = clock()
            officialBridgeCooldownUntil = maxOf(officialBridgeCooldownUntil, now + CIRCUIT_OPEN_MS)
        }
    }

    fun isOfficialBridgeOnCooldown(): Boolean = clock() < officialBridgeCooldownUntil

    internal fun resetForTest(
        newClock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds },
        newSleeper: (suspend (Long) -> Unit)? = null,
    ) {
        clock = newClock
        sleeper = newSleeper ?: { delay(it) }
        pacingDeadline = 0L
        rateLimitDeadline = 0L
        consecutiveGatewayFailures = 0
        gatewayCircuitOpenUntil = 0L
        officialBridgeCooldownUntil = 0L
    }

    private const val REQUEST_INTERVAL_MS = 275L
    private const val DEFAULT_RETRY_AFTER_SECONDS = 30L
    private const val MAX_RETRY_AFTER_SECONDS = 60L
    private const val SEVERE_RATE_LIMIT_OPEN_CIRCUIT_SEC = 15L
    private const val GATEWAY_CIRCUIT_FAILURE_THRESHOLD = 2
    const val CIRCUIT_OPEN_MS = 5L * 60L * 1_000L
}

/** GATEWAY 预设传输端点：中性短路由 + X-API-Key 鉴权头 + 共享节流门。 */
class BangumiGatewayEndpoint(
    private val httpClient: HttpClient,
    baseUrl: String = BangumiGatewayConfig.apiBaseUrl(),
    private val apiKey: String = BangumiGatewayConfig.apiKey(),
) {
    private val base = baseUrl.trimEnd('/')
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** POST /q：服务端固定注入 type=2（仅动画）。 */
    suspend fun searchSubjects(keyword: String, limit: Int, offset: Int = 0): String = execute(
        path = "/q",
        method = HttpMethod.Post,
        body = json.encodeToString(
            GatewaySearchRequest(
                k = keyword,
                limit = limit.coerceIn(1, MAX_SEARCH_LIMIT),
                offset = offset.coerceAtLeast(0),
            ),
        ),
    )

    suspend fun subject(subjectId: Long, allowNotFound: Boolean = false): String? = try {
        execute("/s/$subjectId")
    } catch (error: BangumiGatewayHttpException) {
        if (allowNotFound && error.statusCode == 404) null else throw error
    }

    /** GET /e/{id}：type=0 正片，-1 全量（含 SP/OP/ED）；网关单页上限 100。 */
    suspend fun episodes(
        subjectId: Long,
        limit: Int,
        offset: Int,
        maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES,
        type: Int = 0,
    ): String = execute(
        "/e/$subjectId",
        parameters = mapOf("type" to type.toString()) + pageParameters(limit, offset),
        maxBytes = maxBytes,
    )

    suspend fun episodeComments(episodeId: Long, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/ec/$episodeId", maxBytes = maxBytes)

    private fun pageParameters(limit: Int, offset: Int): Map<String, String> = mapOf(
        "limit" to limit.coerceIn(1, MAX_PAGE_LIMIT).toString(),
        "offset" to offset.coerceAtLeast(0).toString(),
    )

    private suspend fun execute(
        path: String,
        method: HttpMethod = HttpMethod.Get,
        parameters: Map<String, String> = emptyMap(),
        body: String? = null,
        maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES,
    ): String {
        BangumiGatewayRequestGate.awaitRequestSlot()
        try {
            val payload = httpClient.prepareRequest(base + path) {
                this.method = method
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                header(HttpHeaders.UserAgent, USER_AGENT)
                header("X-API-Key", apiKey)
                parameters.forEach { (name, value) -> parameter(name, value) }
                body?.let {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(it)
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val status = response.status.value
                    val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                    response.bodyAsChannel().cancel(null)
                    if (status == HTTP_TOO_MANY_REQUESTS) {
                        BangumiGatewayRequestGate.recordRateLimit(retryAfter)
                        throw BangumiGatewayHttpException(status, retryAfter)
                    }
                    if (status >= 500) {
                        BangumiGatewayRequestGate.recordGatewayFailure()
                    }
                    throw BangumiGatewayHttpException(status, retryAfter)
                }
                readLimitedJson(response.bodyAsChannel(), maxBytes)
            }
            BangumiGatewayRequestGate.recordGatewaySuccess()
            return payload
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (httpErr: BangumiGatewayHttpException) {
            throw httpErr
        } catch (rateErr: BangumiRateLimitException) {
            throw rateErr
        } catch (apiErr: BangumiApiException) {
            throw apiErr
        } catch (serErr: kotlinx.serialization.SerializationException) {
            throw serErr
        } catch (ioErr: Throwable) {
            BangumiGatewayRequestGate.recordGatewayFailure()
            throw ioErr
        }
    }

    private companion object {
        val USER_AGENT: String get() = BangumiGatewayConfig.userAgent()
        const val MAX_SEARCH_LIMIT = 20
        const val MAX_PAGE_LIMIT = 100
        const val DEFAULT_JSON_LIMIT_BYTES = 1024 * 1024
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}

@Serializable
private data class GatewaySearchRequest(
    val k: String,
    val limit: Int,
    val offset: Int,
    val sort: String = "match",
)

/** 图片等静态资源请求的网关鉴权头：同源 Gateway `/bgm/i` 同时要求应用 UA 与 X-API-Key。 */
fun gatewayImageAuthHeaders(url: String): Map<String, String> {
    val origin = httpOrigin(url) ?: return emptyMap()
    val gatewayOrigins = listOfNotNull(
        httpOrigin(BangumiGatewayConfig.apiBaseUrl()),
        httpOrigin(BangumiGatewayConfig.imageBaseUrl()),
    )
    return if (origin in gatewayOrigins) {
        mapOf(
            HttpHeaders.UserAgent to BangumiGatewayConfig.userAgent(),
            "X-API-Key" to BangumiGatewayConfig.apiKey(),
        )
    } else emptyMap()
}

/** 所有 Bangumi 图片下载使用的请求头（官方源与网关源均带应用 UA，同源网关自动附加 X-API-Key）。 */
fun bangumiImageRequestHeaders(url: String): Map<String, String> = buildMap {
    put(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
    putAll(gatewayImageAuthHeaders(url))
}

private data class HttpOrigin(val scheme: String, val host: String, val port: Int)

private fun httpOrigin(url: String): HttpOrigin? {
    val parsed = runCatching { Url(url) }.getOrNull() ?: return null
    val scheme = parsed.protocol.name.lowercase()
    if (scheme != "http" && scheme != "https") return null
    return HttpOrigin(scheme, parsed.host.lowercase(), parsed.port)
}
