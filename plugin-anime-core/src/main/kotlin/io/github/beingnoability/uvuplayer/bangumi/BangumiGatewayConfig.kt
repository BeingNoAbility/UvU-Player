package io.github.beingnoability.uvuplayer.bangumi

import io.github.beingnoability.uvuplayer.core.network.APP_USER_AGENT
import io.github.beingnoability.uvuplayer.core.network.createStrictHttpClient
import io.github.beingnoability.uvuplayer.core.security.GATEWAY_CLIENT_MASK
import io.github.beingnoability.uvuplayer.core.security.OBFUSCATED_GATEWAY_API_KEY_HEX
import io.github.beingnoability.uvuplayer.core.security.decodeGatewayUserAgent
import io.github.beingnoability.uvuplayer.core.security.decodeObfuscatedClientValue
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

    fun apiBaseUrl(): String = decodeObfuscatedClientValue(OBFUSCATED_API_BASE_URL_HEX, GATEWAY_CLIENT_MASK)

    fun imageBaseUrl(): String = decodeObfuscatedClientValue(OBFUSCATED_IMAGE_BASE_URL_HEX, GATEWAY_CLIENT_MASK)

    fun apiKey(): String = decodeObfuscatedClientValue(OBFUSCATED_GATEWAY_API_KEY_HEX, GATEWAY_CLIENT_MASK)

    fun userAgent(): String = decodeGatewayUserAgent()
}

/** 网关 HTTP 错误（携带状态码），继承 [BangumiApiException]。 */
class BangumiGatewayHttpException(val statusCode: Int) :
    BangumiApiException("Bangumi gateway HTTP $statusCode")

/**
 * 网关 JSON 请求进程级节流门：使用单调时钟 275ms 节流间隔，命中 429 时依据 Retry-After 设置共享退避窗口。
 */
object BangumiGatewayRequestGate {
    private val mutex = Mutex()
    private var nextRequestAt = 0L
    private val monotonicOrigin = TimeSource.Monotonic.markNow()
    private var clock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }
    private var sleeper: suspend (Long) -> Unit = { delay(it) }

    suspend fun awaitRequestSlot() {
        while (true) {
            val waitMillis = mutex.withLock {
                val now = clock()
                val remaining = (nextRequestAt - now).coerceAtLeast(0L)
                if (remaining == 0L) {
                    nextRequestAt = now + REQUEST_INTERVAL_MS
                }
                remaining
            }
            if (waitMillis == 0L) return
            sleeper(waitMillis)
        }
    }

    suspend fun recordRateLimit(retryAfterSeconds: Long?) {
        val seconds = (retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS)
            .coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
        mutex.withLock {
            val deadline = clock() + seconds * 1_000L
            nextRequestAt = maxOf(nextRequestAt, deadline)
        }
    }

    internal fun resetForTest(
        newClock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds },
        newSleeper: (suspend (Long) -> Unit)? = null,
    ) {
        clock = newClock
        sleeper = newSleeper ?: { delay(it) }
        nextRequestAt = 0L
    }

    private const val REQUEST_INTERVAL_MS = 275L
    private const val DEFAULT_RETRY_AFTER_SECONDS = 30L
    private const val MAX_RETRY_AFTER_SECONDS = 60L
}

/** GATEWAY 预设传输端点：中性短路由 + X-API-Key 鉴权头 + 共享节流门。 */
class BangumiGatewayEndpoint(
    private val httpClient: HttpClient = createStrictHttpClient(),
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

    suspend fun seasonComments(subjectId: Long, limit: Int, offset: Int, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/c/$subjectId", parameters = pageParameters(limit, offset), maxBytes = maxBytes)

    suspend fun subjectTopics(subjectId: Long, limit: Int, offset: Int, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/t/$subjectId", parameters = pageParameters(limit, offset), maxBytes = maxBytes)

    suspend fun topicDetail(topicId: Long, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/d/$topicId", maxBytes = maxBytes)

    suspend fun subjectReviews(subjectId: Long, limit: Int, offset: Int, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/rv/$subjectId", parameters = pageParameters(limit, offset), maxBytes = maxBytes)

    suspend fun reviewDetail(blogId: Long, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/rd/$blogId", maxBytes = maxBytes)

    suspend fun reviewComments(blogId: Long, maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES): String =
        execute("/rdc/$blogId", maxBytes = maxBytes)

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
        return httpClient.prepareRequest(base + path) {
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
                val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                response.bodyAsChannel().cancel(null)
                if (response.status.value == HTTP_TOO_MANY_REQUESTS) {
                    BangumiGatewayRequestGate.recordRateLimit(retryAfter)
                }
                throw BangumiGatewayHttpException(response.status.value)
            }
            readLimitedJson(response.bodyAsChannel(), maxBytes)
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
    put(HttpHeaders.UserAgent, APP_USER_AGENT)
    putAll(gatewayImageAuthHeaders(url))
}

private data class HttpOrigin(val scheme: String, val host: String, val port: Int)

private fun httpOrigin(url: String): HttpOrigin? {
    val parsed = runCatching { Url(url) }.getOrNull() ?: return null
    val scheme = parsed.protocol.name.lowercase()
    if (scheme != "http" && scheme != "https") return null
    return HttpOrigin(scheme, parsed.host.lowercase(), parsed.port)
}
