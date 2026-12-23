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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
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
    override val statusCode: Int,
    val retryAfterSeconds: Long? = null,
) : BangumiApiException("Bangumi gateway HTTP $statusCode", statusCode)

/** 网关单次请求协程级超时（继承 IOException 而非 CancellationException，避免误杀外层协程并触发故障转移）。 */
class BangumiGatewayTimeoutException(
    val timeoutMs: Long,
) : IOException("Bangumi gateway timed out after ${timeoutMs}ms")

/** 官方/自定义 JSON 接口单次请求协程级超时（继承 IOException，覆盖多 IP 串联连接超时与 60s 媒体读超时）。 */
class BangumiRequestTimeoutException(
    val timeoutMs: Long,
) : IOException("Bangumi request timed out after ${timeoutMs}ms")

/** 内置网关与官方回落均处于冷却/不可达时的快速失败异常（避免反复死等）。 */
class BangumiBothPathsUnavailableException(
    message: String = "Bangumi gateway and official fallback are temporarily unavailable",
) : IOException(message)

/** 区分边缘强缓存路由（如 `/s/{id}`）与动态回源路由（`/q`、`/e`、`/ec`），避免缓存命中冲毁回源失败计数。 */
enum class GatewayRouteHealth {
    EDGE_CACHED,
    DYNAMIC_ORIGIN,
}

/** 网关熔断放行许可：正常闭路、半开单探针、或开路跳过直走官方。 */
enum class GatewayRoutePermit {
    CLOSED_ALLOW,
    HALF_OPEN_PROBE,
    OPEN_SKIP,
}

/**
 * 网关 JSON 请求进程级节流门与条件熔断状态机：
 * 1) 严格区分 `pacingDeadline`（275ms 正常节流）与 `rateLimitDeadline`（HTTP 429 立即快速失败）；
 * 2) 渐进式网关熔断（`90s → 180s → 300s`）+ **Half-Open 单探针**（防惊群 & 断网恢复自愈）；
 * 3) 条件即刻熔断：网关超时后若内联官方回落成功，证实网关异常且官方可达，立即打开短熔断；若官方也失败则记官方冷却，绝不把大陆直连用户锁死在官方黑洞；
 * 4) 边缘缓存路由（`/s/{id}`）命中不清零动态回源失败计数；
 * 5) `officialBridgeCooldownUntil`（5 分钟）与 `officialFallbackCooldownUntil`（90 秒）双向防双死连环卡顿。
 */
object BangumiGatewayRequestGate {
    private val mutex = Mutex()
    private var pacingDeadline = 0L
    private var rateLimitDeadline = 0L
    private var consecutiveGatewayFailures = 0
    private var gatewayCircuitStrikes = 0
    private var halfOpenProbeInFlight = false
    private var doubleDeadProbeNotBefore = 0L
    @Volatile
    private var gatewayCircuitOpenUntil = 0L
    @Volatile
    private var officialBridgeCooldownUntil = 0L
    @Volatile
    private var officialFallbackCooldownUntil = 0L
    @Volatile
    private var officialV0CooldownUntil = 0L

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

    /**
     * 申请网关放行许可：
     * - 冷却期内返回 [GatewayRoutePermit.OPEN_SKIP]；
     * - 当官方回落也在冷却（大陆双死窗口）且距离上次双死探测已过 [DOUBLE_DEAD_PROBE_INTERVAL_MS]（15s）时，
     *   允许单飞 [GatewayRoutePermit.HALF_OPEN_PROBE] 探测网关是否已恢复，避免大陆用户被锁死长达 5 分钟；
     * - 冷却到期仅放行单个 [GatewayRoutePermit.HALF_OPEN_PROBE]。
     */
    suspend fun acquireGatewayRoutePermit(
        allowDoubleDeadProbe: Boolean = true,
    ): GatewayRoutePermit = mutex.withLock {
        val now = clock()
        if (gatewayCircuitOpenUntil == 0L) return@withLock GatewayRoutePermit.CLOSED_ALLOW
        if (now < gatewayCircuitOpenUntil) {
            if (allowDoubleDeadProbe &&
                now < officialFallbackCooldownUntil &&
                !halfOpenProbeInFlight &&
                now >= doubleDeadProbeNotBefore
            ) {
                halfOpenProbeInFlight = true
                doubleDeadProbeNotBefore = now + DOUBLE_DEAD_PROBE_INTERVAL_MS
                return@withLock GatewayRoutePermit.HALF_OPEN_PROBE
            }
            return@withLock GatewayRoutePermit.OPEN_SKIP
        }
        if (halfOpenProbeInFlight) return@withLock GatewayRoutePermit.OPEN_SKIP
        halfOpenProbeInFlight = true
        GatewayRoutePermit.HALF_OPEN_PROBE
    }

    /** 协程取消或非故障错误退出半开探针时必须归还探针占用，杜绝永久锁死。 */
    suspend fun releaseHalfOpenProbe() {
        mutex.withLock {
            halfOpenProbeInFlight = false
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
                openGatewayCircuitLocked(now)
            }
        }
    }

    suspend fun recordGatewaySuccess(
        routeHealth: GatewayRouteHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
        wasHalfOpenProbe: Boolean = false,
    ) {
        mutex.withLock {
            if (wasHalfOpenProbe) {
                halfOpenProbeInFlight = false
            }
            // 仅动态回源路由（/q、/e、/ec）成功才关闭熔断并清零计数；
            // EDGE_CACHED（/s/{id}）边缓命中仅释放探针占用，严禁误关回源熔断器
            if (routeHealth == GatewayRouteHealth.DYNAMIC_ORIGIN) {
                consecutiveGatewayFailures = 0
                gatewayCircuitStrikes = 0
                gatewayCircuitOpenUntil = 0L
                doubleDeadProbeNotBefore = 0L
            }
        }
    }

    suspend fun recordGatewayFailure(wasHalfOpenProbe: Boolean = false): Boolean = mutex.withLock {
        val now = clock()
        if (wasHalfOpenProbe) {
            halfOpenProbeInFlight = false
            openGatewayCircuitLocked(now)
            return@withLock true
        }
        consecutiveGatewayFailures++
        if (consecutiveGatewayFailures >= GATEWAY_CIRCUIT_FAILURE_THRESHOLD) {
            openGatewayCircuitLocked(now)
            true
        } else {
            false
        }
    }

    /**
     * 网关单次超时/失败后若内联官方回落成功，证实网关退化且官方可达，立即打开当前档位短熔断（90s→180s→300s），
     * 避免同一次归因的后续关键词或 `/e`、`/ec` 再次撞墙（若本次失败已开路则幂等不重复升档）。
     */
    suspend fun recordGatewayConfirmedDegradedByOfficialSuccess() {
        mutex.withLock {
            val now = clock()
            if (now >= gatewayCircuitOpenUntil) {
                openGatewayCircuitLocked(now)
            }
        }
    }

    private fun openGatewayCircuitLocked(now: Long) {
        val cooldown = GATEWAY_BACKOFF_SCHEDULE_MS[gatewayCircuitStrikes.coerceAtMost(GATEWAY_BACKOFF_SCHEDULE_MS.lastIndex)]
        gatewayCircuitOpenUntil = maxOf(gatewayCircuitOpenUntil, now + cooldown)
        gatewayCircuitStrikes = (gatewayCircuitStrikes + 1).coerceAtMost(GATEWAY_BACKOFF_SCHEDULE_MS.lastIndex)
        consecutiveGatewayFailures = 0
        doubleDeadProbeNotBefore = maxOf(doubleDeadProbeNotBefore, now + DOUBLE_DEAD_PROBE_INTERVAL_MS)
    }

    fun isGatewayCircuitOpen(): Boolean = clock() < gatewayCircuitOpenUntil

    suspend fun recordOfficialBridgeFailure() {
        mutex.withLock {
            val now = clock()
            officialBridgeCooldownUntil = maxOf(officialBridgeCooldownUntil, now + CIRCUIT_OPEN_MS)
        }
    }

    fun isOfficialBridgeOnCooldown(): Boolean = clock() < officialBridgeCooldownUntil

    suspend fun recordOfficialFallbackFailure() {
        mutex.withLock {
            val now = clock()
            officialFallbackCooldownUntil = maxOf(officialFallbackCooldownUntil, now + OFFICIAL_FALLBACK_COOLDOWN_MS)
        }
    }

    suspend fun recordOfficialFallbackSuccess() {
        mutex.withLock {
            officialFallbackCooldownUntil = 0L
        }
    }

    fun isOfficialFallbackOnCooldown(): Boolean = clock() < officialFallbackCooldownUntil

    suspend fun recordOfficialV0Failure() {
        mutex.withLock {
            val now = clock()
            officialV0CooldownUntil = maxOf(officialV0CooldownUntil, now + OFFICIAL_V0_COOLDOWN_MS)
        }
    }

    suspend fun recordOfficialV0Success() {
        mutex.withLock {
            officialV0CooldownUntil = 0L
        }
    }

    fun isOfficialV0OnCooldown(): Boolean = clock() < officialV0CooldownUntil

    /** 用户手动点刷新/重试或切换线路/代理后立即解除瞬时熔断与冷却锁。 */
    suspend fun resetHealthState(clearRateLimit: Boolean = false) {
        mutex.withLock {
            if (clearRateLimit) rateLimitDeadline = 0L
            consecutiveGatewayFailures = 0
            gatewayCircuitStrikes = 0
            halfOpenProbeInFlight = false
            doubleDeadProbeNotBefore = 0L
            gatewayCircuitOpenUntil = 0L
            officialBridgeCooldownUntil = 0L
            officialFallbackCooldownUntil = 0L
            officialV0CooldownUntil = 0L
        }
    }

    internal fun resetForTest(
        newClock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds },
        newSleeper: (suspend (Long) -> Unit)? = null,
    ) {
        clock = newClock
        sleeper = newSleeper ?: { delay(it) }
        pacingDeadline = 0L
        rateLimitDeadline = 0L
        consecutiveGatewayFailures = 0
        gatewayCircuitStrikes = 0
        halfOpenProbeInFlight = false
        doubleDeadProbeNotBefore = 0L
        gatewayCircuitOpenUntil = 0L
        officialBridgeCooldownUntil = 0L
        officialFallbackCooldownUntil = 0L
        officialV0CooldownUntil = 0L
    }

    private const val REQUEST_INTERVAL_MS = 275L
    private const val DEFAULT_RETRY_AFTER_SECONDS = 30L
    private const val MAX_RETRY_AFTER_SECONDS = 60L
    private const val SEVERE_RATE_LIMIT_OPEN_CIRCUIT_SEC = 15L
    private const val GATEWAY_CIRCUIT_FAILURE_THRESHOLD = 2
    val GATEWAY_BACKOFF_SCHEDULE_MS = longArrayOf(90_000L, 180_000L, 300_000L)
    const val OFFICIAL_FALLBACK_COOLDOWN_MS = 90_000L
    const val OFFICIAL_V0_COOLDOWN_MS = 120_000L
    const val DOUBLE_DEAD_PROBE_INTERVAL_MS = 15_000L
    const val CIRCUIT_OPEN_MS = 5L * 60L * 1_000L
}

/** GATEWAY 预设传输端点：中性短路由 + X-API-Key 鉴权头 + 共享节流门 + 独立 8s 协程超时。 */
class BangumiGatewayEndpoint(
    private val httpClient: HttpClient,
    baseUrl: String = BangumiGatewayConfig.apiBaseUrl(),
    private val apiKey: String = BangumiGatewayConfig.apiKey(),
    private val requestTimeoutMs: Long = DEFAULT_GATEWAY_TIMEOUT_MS,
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
    suspend fun searchSubjects(
        keyword: String,
        limit: Int,
        offset: Int = 0,
        wasHalfOpenProbe: Boolean = false,
    ): String = execute(
        path = "/q",
        method = HttpMethod.Post,
        body = json.encodeToString(
            GatewaySearchRequest(
                k = keyword,
                limit = limit.coerceIn(1, MAX_SEARCH_LIMIT),
                offset = offset.coerceAtLeast(0),
            ),
        ),
        routeHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

    suspend fun subject(
        subjectId: Long,
        allowNotFound: Boolean = false,
        wasHalfOpenProbe: Boolean = false,
    ): String? = try {
        execute(
            path = "/s/$subjectId",
            routeHealth = GatewayRouteHealth.EDGE_CACHED,
            wasHalfOpenProbe = wasHalfOpenProbe,
        )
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
        wasHalfOpenProbe: Boolean = false,
    ): String = execute(
        path = "/e/$subjectId",
        parameters = mapOf("type" to type.toString()) + pageParameters(limit, offset),
        maxBytes = maxBytes,
        routeHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

    suspend fun episodeComments(
        episodeId: Long,
        maxBytes: Int = DEFAULT_JSON_LIMIT_BYTES,
        wasHalfOpenProbe: Boolean = false,
    ): String = execute(
        path = "/ec/$episodeId",
        maxBytes = maxBytes,
        routeHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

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
        routeHealth: GatewayRouteHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
        wasHalfOpenProbe: Boolean = false,
    ): String {
        var probeSettled = !wasHalfOpenProbe
        try {
            BangumiGatewayRequestGate.awaitRequestSlot()
            val payload = withTimeoutOrNull(requestTimeoutMs) {
                httpClient.prepareRequest(base + path) {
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
                            BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
                            probeSettled = true
                        }
                        throw BangumiGatewayHttpException(status, retryAfter)
                    }
                    readLimitedJson(response.bodyAsChannel(), maxBytes)
                }
            } ?: throw BangumiGatewayTimeoutException(requestTimeoutMs)
            BangumiGatewayRequestGate.recordGatewaySuccess(routeHealth = routeHealth, wasHalfOpenProbe = wasHalfOpenProbe)
            probeSettled = true
            return payload
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (timeoutErr: BangumiGatewayTimeoutException) {
            BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
            probeSettled = true
            throw timeoutErr
        } catch (httpErr: BangumiGatewayHttpException) {
            throw httpErr
        } catch (rateErr: BangumiRateLimitException) {
            throw rateErr
        } catch (apiErr: BangumiApiException) {
            throw apiErr
        } catch (serErr: kotlinx.serialization.SerializationException) {
            throw serErr
        } catch (ioErr: Throwable) {
            BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
            probeSettled = true
            throw ioErr
        } finally {
            if (!probeSettled) {
                withContext(NonCancellable) {
                    BangumiGatewayRequestGate.releaseHalfOpenProbe()
                }
            }
        }
    }

    private companion object {
        val USER_AGENT: String get() = BangumiGatewayConfig.userAgent()
        const val MAX_SEARCH_LIMIT = 20
        const val MAX_PAGE_LIMIT = 100
        const val DEFAULT_JSON_LIMIT_BYTES = 1024 * 1024
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val DEFAULT_GATEWAY_TIMEOUT_MS = 8_000L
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
