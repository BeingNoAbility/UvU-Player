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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.time.TimeSource

internal data class BangumiBuiltinGatewaySpec(
    val baseUrl: String,
    val apiKey: String,
) {
    val normalizedBaseUrl: String = normalizeBangumiGatewayBaseUrl(baseUrl)
    val isConfigured: Boolean
        get() = normalizedBaseUrl.isNotEmpty() &&
            apiKey.isNotBlank() &&
            apiKey.toByteArray(Charsets.UTF_8).size <= MAX_BANGUMI_GATEWAY_KEY_BYTES
}

internal fun defaultBangumiBuiltinGatewaySpec(): BangumiBuiltinGatewaySpec =
    BangumiBuiltinGatewaySpec(
        baseUrl = BuiltinBangumiGatewayConfig.baseUrl,
        apiKey = BuiltinBangumiGatewayConfig.apiKey,
    )

/** 网关图片代理精确作用域（仅在启用网关图床时对精确同源+路径前缀附加 Bearer 凭据）。 */
internal data class GatewayImageAuthSpec(
    val scheme: String,
    val host: String,
    val port: Int,
    val normalizedPathPrefix: String,
    val apiKey: String,
) {
    fun matches(url: String): Boolean {
        if ('\\' in url || '#' in url) return false
        val parsed = runCatching { Url(url) }.getOrNull() ?: return false
        if (parsed.user != null || parsed.password != null) return false
        if (parsed.protocol.name.lowercase() != scheme) return false
        if (parsed.host.lowercase() != host) return false
        if (parsed.port != port) return false
        val rawPath = parsed.encodedPath
        val lowerPath = rawPath.lowercase()
        if ("%2e" in lowerPath || "%2f" in lowerPath || "%5c" in lowerPath) return false
        if (rawPath.split('/').any { it == "." || it == ".." }) return false
        if (normalizedPathPrefix == "/") return true
        return rawPath == normalizedPathPrefix || rawPath.startsWith("$normalizedPathPrefix/")
    }

    companion object {
        fun fromBaseUrl(imageBaseUrl: String, apiKey: String): GatewayImageAuthSpec? {
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) return null
            val parsed = runCatching { Url(imageBaseUrl.trim()) }.getOrNull() ?: return null
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val host = parsed.host.lowercase()
            if (host.isBlank() || host == OFFICIAL_LAIN_HOST) return null
            val rawPath = parsed.encodedPath.trimEnd('/')
            val prefix = if (rawPath.isEmpty()) "/" else rawPath
            return GatewayImageAuthSpec(
                scheme = scheme,
                host = host,
                port = parsed.port,
                normalizedPathPrefix = prefix,
                apiKey = trimmedKey,
            )
        }
    }
}

/** 网关 HTTP 错误（携带状态码与可选 Retry-After），继承 [BangumiApiException]。 */
class BangumiGatewayHttpException(
    override val statusCode: Int,
    val retryAfterSeconds: Long? = null,
    message: String = "Bangumi gateway HTTP $statusCode",
) : BangumiApiException(message, statusCode)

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

/** 区分边缘缓存命中（`X-Cache: HIT` 或头缺失）与真实回源（`X-Cache: MISS/BYPASS`），避免缓存命中冲毁回源失败计数。 */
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

internal fun resolveGatewayRouteHealth(xCacheHeader: String?): GatewayRouteHealth =
    when (xCacheHeader?.trim()?.uppercase()) {
        "MISS", "BYPASS" -> GatewayRouteHealth.DYNAMIC_ORIGIN
        else -> GatewayRouteHealth.EDGE_CACHED
    }

/**
 * 内置 cfdanban 网关 JSON 请求进程级节流门与条件熔断状态机：
 * 1) 严格区分 `pacingDeadline`（275ms 正常节流）与 `rateLimitDeadline`（HTTP 429 立即快速失败）；
 * 2) 渐进式网关熔断（`90s → 180s → 300s`）+ **Half-Open 单探针**（防惊群 & 断网恢复自愈）；
 * 3) 条件即刻熔断：网关超时/5xx/401 后若内联官方回落成功，证实网关异常且官方可达，立即打开短熔断；
 * 4) 依据 `X-Cache` 区分 `EDGE_CACHED` 与 `DYNAMIC_ORIGIN`，边缘缓存命中（及缺头反代）不清零回源失败计数；
 * 5) `officialFallbackCooldownUntil`（90 秒）与 `officialV0CooldownUntil`（120 秒）防双死连环卡顿。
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
     *   允许单飞 [GatewayRoutePermit.HALF_OPEN_PROBE] 探测网关是否已恢复；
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
            // 仅真实回源成功（X-Cache: MISS/BYPASS）才关闭熔断并清零计数；
            // EDGE_CACHED（X-Cache: HIT 或头缺失）仅释放探针占用，严禁误关回源熔断器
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

    /** 内置网关收到 401（旧版内置 Key 轮换吊销）时立即打开熔断并切换官方回落。 */
    suspend fun recordGatewayAuthRevoked(wasHalfOpenProbe: Boolean = false) {
        mutex.withLock {
            if (wasHalfOpenProbe) {
                halfOpenProbeInFlight = false
            }
            openGatewayCircuitLocked(clock())
        }
    }

    /**
     * 网关单次超时/失败后若内联官方回落成功，证实网关退化且官方可达，立即打开当前档位短熔断（90s→180s→300s），
     * 避免同一次归因的后续请求再次撞墙（若本次失败已开路则幂等不重复升档）。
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
}

internal data class BangumiGatewayRequest(
    val baseUrl: String,
    val path: String,
    val method: HttpMethod = HttpMethod.Get,
    val parameters: Map<String, String> = emptyMap(),
    val requestBody: String? = null,
    val maxBytes: Int = DEFAULT_GATEWAY_JSON_LIMIT_BYTES,
    val allowNotFound: Boolean = false,
)

/**
 * 统一 cfdanban 网关感知标准 `v0`/`p1` HTTP 传输层：
 * - 1:1 直连标准 `/v0/...` 与 `/p1/...` 路径，附 `Authorization: Bearer` 与诚实 `UVU_PLUGIN_USER_AGENT`；
 * - 内置网关模式（`isBuiltinGateway = true`）接入 [BangumiGatewayRequestGate]、`X-Cache` 判定与 `401` 吊销开路；
 * - 自建网关模式（`isBuiltinGateway = false`）不接入内置熔断也不静默回落官方，但同样享有 12s 超时、`429 Retry-After` 解析与错误体脱敏。
 */
class BangumiGatewayTransport(
    private val httpClient: HttpClient,
    val apiBaseUrl: String,
    val nextBaseUrl: String,
    private val apiKey: String,
    val isBuiltinGateway: Boolean,
    private val requestTimeoutMs: Long = DEFAULT_GATEWAY_TIMEOUT_MS,
) {
    private val normalizedApiBase = apiBaseUrl.trimEnd('/')
    private val normalizedNextBase = nextBaseUrl.trimEnd('/')

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    suspend fun searchSubjects(
        keyword: String,
        limit: Int,
        types: List<Int>,
        wasHalfOpenProbe: Boolean = false,
    ): String? = execute(
        BangumiGatewayRequest(
            baseUrl = normalizedApiBase,
            path = "/v0/search/subjects",
            method = HttpMethod.Post,
            parameters = mapOf("limit" to limit.toString(), "offset" to "0"),
            requestBody = json.encodeToString(
                BangumiSearchRequest.serializer(),
                BangumiSearchRequest(
                    keyword = keyword,
                    sort = "match",
                    filter = BangumiSearchFilter(type = types),
                ),
            ),
        ),
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

    suspend fun subject(
        subjectId: Long,
        allowNotFound: Boolean = true,
        wasHalfOpenProbe: Boolean = false,
    ): String? = execute(
        BangumiGatewayRequest(
            baseUrl = normalizedApiBase,
            path = "/v0/subjects/$subjectId",
            allowNotFound = allowNotFound,
        ),
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

    suspend fun relatedSubjects(
        subjectId: Long,
        allowNotFound: Boolean = true,
        wasHalfOpenProbe: Boolean = false,
    ): String? = execute(
        BangumiGatewayRequest(
            baseUrl = normalizedApiBase,
            path = "/v0/subjects/$subjectId/subjects",
            allowNotFound = allowNotFound,
        ),
        wasHalfOpenProbe = wasHalfOpenProbe,
    )

    suspend fun episodes(
        subjectId: Long,
        limit: Int,
        offset: Int,
        maxBytes: Int = DEFAULT_GATEWAY_JSON_LIMIT_BYTES,
        wasHalfOpenProbe: Boolean = false,
    ): String = execute(
        BangumiGatewayRequest(
            baseUrl = normalizedApiBase,
            path = "/v0/episodes",
            parameters = mapOf(
                "subject_id" to subjectId.toString(),
                "limit" to limit.toString(),
                "offset" to offset.coerceAtLeast(0).toString(),
            ),
            maxBytes = maxBytes,
        ),
        wasHalfOpenProbe = wasHalfOpenProbe,
    ).orEmpty()

    suspend fun episodeComments(
        episodeId: Long,
        maxBytes: Int = DEFAULT_GATEWAY_JSON_LIMIT_BYTES,
        wasHalfOpenProbe: Boolean = false,
    ): String = execute(
        BangumiGatewayRequest(
            baseUrl = normalizedNextBase,
            path = "/episodes/$episodeId/comments",
            maxBytes = maxBytes,
        ),
        wasHalfOpenProbe = wasHalfOpenProbe,
    ).orEmpty()

    internal suspend fun execute(
        request: BangumiGatewayRequest,
        wasHalfOpenProbe: Boolean = false,
    ): String? {
        if (request.baseUrl.isBlank() || apiKey.isBlank()) {
            throw BangumiApiException("Bangumi gateway is not configured", statusCode = 401)
        }
        var probeSettled = !wasHalfOpenProbe
        try {
            if (isBuiltinGateway) {
                BangumiGatewayRequestGate.awaitRequestSlot()
            }
            val result = withTimeoutOrNull(requestTimeoutMs) {
                httpClient.prepareRequest(request.baseUrl.trimEnd('/') + request.path) {
                    this.method = request.method
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    header(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    request.parameters.forEach { (name, value) -> parameter(name, value) }
                    request.requestBody?.let {
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(it)
                    }
                }.execute { response ->
                    val status = response.status.value
                    if (request.allowNotFound && status == 404) {
                        val health = resolveGatewayRouteHealth(response.headers[X_CACHE_HEADER])
                        response.bodyAsChannel().cancel(null)
                        return@execute GatewayFetchResult(body = null, routeHealth = health)
                    }
                    if (!response.status.isSuccess()) {
                        val headerSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                        val errorBody = readLimitedBangumiErrorText(response.bodyAsChannel())
                        val retryAfter = headerSec ?: extractRetryAfterFromJson(errorBody)
                        val safeSnippet = redactBangumiErrorBody(errorBody).take(300)
                        val msg = if (status == HTTP_TOO_MANY_REQUESTS && retryAfter != null) {
                            "Bangumi HTTP 429 (${retryAfter}s)"
                        } else if (safeSnippet.isNotBlank()) {
                            "Bangumi gateway HTTP $status: $safeSnippet"
                        } else {
                            "Bangumi gateway HTTP $status"
                        }
                        if (isBuiltinGateway) {
                            when {
                                status == HTTP_TOO_MANY_REQUESTS ->
                                    BangumiGatewayRequestGate.recordRateLimit(retryAfter)
                                status == 401 -> {
                                    BangumiGatewayRequestGate.recordGatewayAuthRevoked(wasHalfOpenProbe = wasHalfOpenProbe)
                                    probeSettled = true
                                }
                                status >= 500 -> {
                                    BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
                                    probeSettled = true
                                }
                            }
                            throw BangumiGatewayHttpException(status, retryAfter, msg)
                        }
                        if (status == HTTP_TOO_MANY_REQUESTS) {
                            throw BangumiRateLimitException(retryAfter)
                        }
                        throw BangumiApiException(msg, statusCode = status)
                    }
                    val contentType = response.headers[HttpHeaders.ContentType].orEmpty().lowercase()
                    if (contentType.isNotBlank() && !contentType.startsWith(ContentType.Application.Json.toString())) {
                        response.bodyAsChannel().cancel(null)
                        if (isBuiltinGateway) {
                            BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
                            probeSettled = true
                            throw BangumiGatewayHttpException(502, null, "Bangumi gateway returned non-JSON content")
                        }
                        throw BangumiApiException("Bangumi gateway returned non-JSON content", statusCode = status)
                    }
                    val health = resolveGatewayRouteHealth(response.headers[X_CACHE_HEADER])
                    val body = readLimitedJson(response.bodyAsChannel(), request.maxBytes)
                    GatewayFetchResult(body = body, routeHealth = health)
                }
            } ?: throw if (isBuiltinGateway) {
                BangumiGatewayTimeoutException(requestTimeoutMs)
            } else {
                BangumiRequestTimeoutException(requestTimeoutMs)
            }
            if (isBuiltinGateway) {
                BangumiGatewayRequestGate.recordGatewaySuccess(
                    routeHealth = result.routeHealth,
                    wasHalfOpenProbe = wasHalfOpenProbe,
                )
                probeSettled = true
            }
            return result.body
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (timeoutErr: BangumiGatewayTimeoutException) {
            if (isBuiltinGateway) {
                BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
                probeSettled = true
            }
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
            if (isBuiltinGateway) {
                BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = wasHalfOpenProbe)
                probeSettled = true
            }
            throw ioErr
        } finally {
            if (isBuiltinGateway && !probeSettled) {
                withContext(NonCancellable) {
                    BangumiGatewayRequestGate.releaseHalfOpenProbe()
                }
            }
        }
    }

    private data class GatewayFetchResult(
        val body: String?,
        val routeHealth: GatewayRouteHealth,
    )

    companion object {
        const val DEFAULT_GATEWAY_TIMEOUT_MS = 12_000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val X_CACHE_HEADER = "X-Cache"
    }
}

internal suspend fun readLimitedBangumiErrorText(
    channel: ByteReadChannel,
    limit: Int = ERROR_BODY_LIMIT_BYTES,
): String = try {
    val buf = ByteArray(limit)
    var total = 0
    while (total < limit) {
        val read = channel.readAvailable(buf, total, limit - total)
        if (read <= 0) break
        total += read
    }
    buf.decodeToString(startIndex = 0, endIndex = total)
} finally {
    channel.cancel(null)
}

internal fun extractRetryAfterFromJson(errorBody: String): Long? =
    RETRY_AFTER_JSON_REGEX.find(errorBody)?.groupValues?.getOrNull(1)?.toLongOrNull()

internal fun redactBangumiErrorBody(raw: String): String = raw
    .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\r\\n]+"), "$1<redacted>")
    .replace(Regex("(?i)((?:\\\"?(?:x-api-key|api[_-]?key|appsecret|access[_-]?token|token|password)\\\"?)\\s*[:=]\\s*\\\"?)[^\\s,;&#\\\"']+"), "$1<redacted>")
    .replace(Regex("\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\\b"), "<redacted-key>")

internal const val DEFAULT_GATEWAY_JSON_LIMIT_BYTES = 1024 * 1024
internal const val MAX_BANGUMI_GATEWAY_KEY_BYTES = 512
internal const val OFFICIAL_LAIN_HOST = "lain.bgm.tv"
private const val ERROR_BODY_LIMIT_BYTES = 16 * 1024
private val RETRY_AFTER_JSON_REGEX = Regex(""""retryAfterSeconds"\s*:\s*(\d+)""")
