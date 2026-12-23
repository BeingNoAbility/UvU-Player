package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

open class DandanplayHttpException(
    val statusCode: Int,
    val retryAfterSeconds: Long? = null,
    message: String = "dandanplay HTTP $statusCode",
) : RuntimeException(message)

/** 弹弹play 单次请求协程级超时（继承 IOException 而非 CancellationException，不误杀父协程且可准确归类网络超时）。 */
class DandanplayTimeoutException(
    val timeoutMs: Long,
) : IOException("dandanplay request timed out after ${timeoutMs}ms")

/** 弹弹play 源连续超时/5xx 触发短熔断冷却时的快速失败异常（避免多关键词或切集连续挂死）。 */
class DandanplayCircuitOpenException(
    message: String = "dandanplay server temporarily unavailable",
) : IOException(message)

/** 弹弹play 按 `baseUrl` 隔离的轻量熔断与 Half-Open 单探针门控（防代理/源站宕机时连续撞墙，断网恢复自动探测自愈）。 */
object DandanplaySourceCircuitGate {
    enum class Permit {
        CLOSED_ALLOW,
        HALF_OPEN_PROBE,
        OPEN_SKIP,
    }

    private class EndpointState(
        var consecutiveFailures: Int = 0,
        var strikes: Int = 0,
        @Volatile var openUntilMs: Long = 0L,
        var halfOpenProbeInFlight: Boolean = false,
    )

    private val mutex = Mutex()
    private val states = ConcurrentHashMap<String, EndpointState>()
    private val monotonicOrigin = TimeSource.Monotonic.markNow()
    private var clock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }

    private fun normalizeKey(baseUrl: String): String = baseUrl.trim().trimEnd('/').lowercase()

    private fun stateForLocked(key: String): EndpointState {
        states[key]?.let { return it }
        if (states.size >= MAX_TRACKED_ENDPOINTS) {
            val now = clock()
            val expired = states.entries.firstOrNull { (_, st) -> !st.halfOpenProbeInFlight && now >= st.openUntilMs }
            val evictKey = expired?.key ?: states.keys.firstOrNull { states[it]?.halfOpenProbeInFlight != true }
            if (evictKey != null) states.remove(evictKey)
        }
        return states.computeIfAbsent(key) { EndpointState() }
    }

    suspend fun acquirePermit(baseUrl: String): Permit = mutex.withLock {
        val key = normalizeKey(baseUrl)
        val st = stateForLocked(key)
        val now = clock()
        if (st.openUntilMs == 0L) return@withLock Permit.CLOSED_ALLOW
        if (now < st.openUntilMs) return@withLock Permit.OPEN_SKIP
        if (st.halfOpenProbeInFlight) return@withLock Permit.OPEN_SKIP
        st.halfOpenProbeInFlight = true
        Permit.HALF_OPEN_PROBE
    }

    suspend fun recordSuccess(baseUrl: String, wasHalfOpenProbe: Boolean) {
        mutex.withLock {
            val st = stateForLocked(normalizeKey(baseUrl))
            if (wasHalfOpenProbe) st.halfOpenProbeInFlight = false
            st.consecutiveFailures = 0
            st.strikes = 0
            st.openUntilMs = 0L
        }
    }

    suspend fun recordFailure(baseUrl: String, wasHalfOpenProbe: Boolean): Boolean = mutex.withLock {
        val st = stateForLocked(normalizeKey(baseUrl))
        val now = clock()
        if (wasHalfOpenProbe) {
            st.halfOpenProbeInFlight = false
            openCircuitLocked(st, now)
            return@withLock true
        }
        st.consecutiveFailures++
        if (st.consecutiveFailures >= FAILURE_THRESHOLD) {
            openCircuitLocked(st, now)
            true
        } else {
            false
        }
    }

    suspend fun releaseHalfOpenProbe(baseUrl: String) {
        mutex.withLock {
            states[normalizeKey(baseUrl)]?.halfOpenProbeInFlight = false
        }
    }

    /** 用户主动重试、切换线路或变更扩展代理后立即重置熔断冷却。 */
    suspend fun resetAll() {
        mutex.withLock {
            states.clear()
        }
    }

    suspend fun reset(baseUrl: String) {
        mutex.withLock {
            states.remove(normalizeKey(baseUrl))
        }
    }

    internal fun isCircuitOpenForTest(baseUrl: String): Boolean {
        val st = states[normalizeKey(baseUrl)] ?: return false
        return clock() < st.openUntilMs
    }

    private fun openCircuitLocked(st: EndpointState, now: Long) {
        val cooldown = BACKOFF_SCHEDULE_MS[st.strikes.coerceAtMost(BACKOFF_SCHEDULE_MS.lastIndex)]
        st.openUntilMs = maxOf(st.openUntilMs, now + cooldown)
        st.strikes = (st.strikes + 1).coerceAtMost(BACKOFF_SCHEDULE_MS.lastIndex)
        st.consecutiveFailures = 0
    }

    internal fun resetForTest(newClock: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }) {
        clock = newClock
        states.clear()
    }

    private const val MAX_TRACKED_ENDPOINTS = 32
    private const val FAILURE_THRESHOLD = 2
    val BACKOFF_SCHEDULE_MS = longArrayOf(60_000L, 120_000L)
}

class DandanplayApi(
    private val httpClient: HttpClient,
    private val appId: String = "",
    private val appSecret: String = "",
    private val baseUrl: String = OFFICIAL_BASE_URL,
    private val proxyApiKey: String? = null,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val useProxy: Boolean get() = !proxyApiKey.isNullOrBlank()

    private fun authHeaders(path: String): Map<String, String> {
        if (useProxy) {
            val isBuiltInGateway = baseUrl.trimEnd('/').equals(DandanplayProxyConfig.proxyUrl().trimEnd('/'), ignoreCase = true)
            val ua = if (isBuiltInGateway) DandanplayProxyConfig.userAgent() else UVU_PLUGIN_USER_AGENT
            return mapOf(
                "Authorization" to "Bearer $proxyApiKey",
                "Accept" to "application/json",
                "User-Agent" to ua,
            )
        }
        val ts = currentTimeMillis() / 1000
        return mapOf(
            "X-AppId" to appId,
            "X-Timestamp" to ts.toString(),
            "X-Signature" to dandanplaySignature(appId, ts, path, appSecret),
            "Accept" to "application/json",
            "User-Agent" to UVU_PLUGIN_USER_AGENT,
        )
    }

    private suspend fun get(path: String, query: String = ""): String {
        val url = baseUrl.trimEnd('/') + path + if (query.isEmpty()) "" else "?$query"
        return execute(path, url, HttpMethod.Get)
    }

    private suspend fun post(path: String, body: String): String =
        execute(path, baseUrl.trimEnd('/') + path, HttpMethod.Post, body)

    private suspend fun execute(path: String, url: String, method: HttpMethod, body: String? = null): String {
        val permit = DandanplaySourceCircuitGate.acquirePermit(baseUrl)
        if (permit == DandanplaySourceCircuitGate.Permit.OPEN_SKIP) {
            throw DandanplayCircuitOpenException()
        }
        val wasHalfOpen = permit == DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE
        var probeSettled = !wasHalfOpen
        val maxAttempts = if (useProxy && !wasHalfOpen) 2 else 1
        var attempt = 0
        val callStartMark = TimeSource.Monotonic.markNow()
        val totalCallCapMs = if (maxAttempts > 1) requestTimeoutMs + RETRY_EXTRA_BUDGET_MS else requestTimeoutMs
        try {
            while (true) {
                attempt++
                val remainingCallMs = (totalCallCapMs - callStartMark.elapsedNow().inWholeMilliseconds).coerceAtLeast(1L)
                val attemptTimeoutMs = minOf(requestTimeoutMs, remainingCallMs)
                val outcome = withTimeoutOrNull(attemptTimeoutMs) {
                    httpClient.prepareRequest(url) {
                        this.method = method
                        authHeaders(path).forEach { (key, value) -> header(key, value) }
                        body?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it)
                        }
                    }.execute { response ->
                        if (response.status.value == 429 && attempt < maxAttempts) {
                            val headerSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                            val errorBody = readLimitedBody(response.bodyAsChannel(), ERROR_RESPONSE_LIMIT_BYTES)
                            val bodySec = Regex(""""retryAfterSeconds"\s*:\s*(\d+)""").find(errorBody)?.groupValues?.getOrNull(1)?.toLongOrNull()
                            val sec = (headerSec ?: bodySec ?: 1L).coerceIn(1L, 3L)
                            AttemptOutcome(body = null, retryDelayMs = sec * 1_000L)
                        } else if (!response.status.isSuccess()) {
                            val status = response.status.value
                            val headerSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                            val errorBody = readLimitedBody(response.bodyAsChannel(), ERROR_RESPONSE_LIMIT_BYTES)
                            val bodySec = if (status == 429) {
                                Regex(""""retryAfterSeconds"\s*:\s*(\d+)""").find(errorBody)?.groupValues?.getOrNull(1)?.toLongOrNull()
                            } else null
                            throw DandanplayHttpException(
                                statusCode = status,
                                retryAfterSeconds = headerSec ?: bodySec,
                                message = "dandanplay HTTP $status: ${redactErrorBody(errorBody).take(300)}",
                            )
                        } else {
                            AttemptOutcome(body = readLimitedBody(response.bodyAsChannel(), JSON_RESPONSE_LIMIT_BYTES), retryDelayMs = null)
                        }
                    }
                } ?: throw DandanplayTimeoutException(requestTimeoutMs)
                if (outcome.body != null) {
                    DandanplaySourceCircuitGate.recordSuccess(baseUrl, wasHalfOpen)
                    probeSettled = true
                    return outcome.body
                }
                delay(outcome.retryDelayMs ?: 1_000L)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (httpErr: DandanplayHttpException) {
            if (httpErr.statusCode >= 500) {
                DandanplaySourceCircuitGate.recordFailure(baseUrl, wasHalfOpen)
                probeSettled = true
            }
            throw httpErr
        } catch (timeoutErr: DandanplayTimeoutException) {
            DandanplaySourceCircuitGate.recordFailure(baseUrl, wasHalfOpen)
            probeSettled = true
            throw timeoutErr
        } catch (serErr: kotlinx.serialization.SerializationException) {
            throw serErr
        } catch (ioErr: Throwable) {
            DandanplaySourceCircuitGate.recordFailure(baseUrl, wasHalfOpen)
            probeSettled = true
            throw ioErr
        } finally {
            if (!probeSettled) {
                withContext(NonCancellable) {
                    DandanplaySourceCircuitGate.releaseHalfOpenProbe(baseUrl)
                }
            }
        }
    }

    private fun redactErrorBody(raw: String): String = raw
        .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\r\\n]+"), "$1<redacted>")
        .replace(Regex("(?i)((?:\\\"?(?:x-api-key|api[_-]?key|appsecret|proxyapikey|access[_-]?token|token|password)\\\"?)\\s*[:=]\\s*\\\"?)[^\\s,;&#\\\"']+"), "$1<redacted>")
        .replace(Regex("\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\\b"), "<redacted-key>")

    private suspend fun readLimitedBody(channel: ByteReadChannel, limit: Int): String = try {
        var bytes = ByteArray(INITIAL_RESPONSE_BUFFER_BYTES.coerceAtMost(limit + 1))
        var total = 0
        while (true) {
            if (total == bytes.size) {
                val expanded = (bytes.size * 2).coerceAtMost(limit + 1)
                if (expanded == bytes.size) break
                bytes = bytes.copyOf(expanded)
            }
            val read = channel.readAvailable(bytes, total, bytes.size - total)
            if (read <= 0) break
            total += read
        }
        if (total > limit) throw RuntimeException("dandanplay response exceeded size limit")
        bytes.copyOf(total).decodeToString()
    } finally {
        channel.cancel(null)
    }

    suspend fun searchEpisodesByTmdb(tmdbId: Long): DandanplaySearchEpisodesResponse {
        val body = get("/api/v2/search/episodes", "tmdbId=$tmdbId")
        return json.decodeFromString(DandanplaySearchEpisodesResponse.serializer(), body)
    }

    suspend fun match(fileName: String, fileHash: String, fileSize: Long): DandanplayMatchResponse {
        val req = DandanplayMatchRequest(fileName, fileHash, fileSize, "hashAndFileName")
        val body = post("/api/v2/match", json.encodeToString(DandanplayMatchRequest.serializer(), req))
        return json.decodeFromString(DandanplayMatchResponse.serializer(), body)
    }

    suspend fun comment(episodeId: Long, withRelated: Boolean = true): DandanplayCommentResponse {
        val q = "withRelated=${if (withRelated) "true" else "false"}&chConvert=1"
        val body = get("/api/v2/comment/$episodeId", q)
        return json.decodeFromString(DandanplayCommentResponse.serializer(), body)
    }

    suspend fun searchAnime(keyword: String): DandanplaySearchAnimeResponse {
        val body = get("/api/v2/search/anime", "keyword=${keyword.encodeURLParameter()}")
        return json.decodeFromString(DandanplaySearchAnimeResponse.serializer(), body)
    }

    private data class AttemptOutcome(
        val body: String?,
        val retryDelayMs: Long?,
    )

    private data class CachedBangumi(
        val response: DandanplayBangumiResponse,
        val expiresAtMs: Long,
    )

    suspend fun bangumi(animeId: Long): DandanplayBangumiResponse {
        val cacheKey = baseUrl.trimEnd('/') to animeId
        val now = currentTimeMillis()
        bangumiCacheMutex.withLock {
            val cached = bangumiCache[cacheKey]
            if (cached != null) {
                if (cached.expiresAtMs > now) return cached.response
                bangumiCache.remove(cacheKey)
            }
        }
        val body = get("/api/v2/bangumi/$animeId")
        val parsed = json.decodeFromString(DandanplayBangumiResponse.serializer(), body)
        if (parsed.bangumi != null) {
            bangumiCacheMutex.withLock {
                bangumiCache[cacheKey] = CachedBangumi(parsed, currentTimeMillis() + BANGUMI_MEMORY_CACHE_TTL_MS)
            }
        }
        return parsed
    }

    companion object {
        const val OFFICIAL_BASE_URL = "https://api.dandanplay.net"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
        private const val RETRY_EXTRA_BUDGET_MS = 5_000L
        private const val JSON_RESPONSE_LIMIT_BYTES = 4 * 1024 * 1024
        private const val ERROR_RESPONSE_LIMIT_BYTES = 16 * 1024
        private const val INITIAL_RESPONSE_BUFFER_BYTES = 32 * 1024
        private const val BANGUMI_MEMORY_CACHE_TTL_MS = 10 * 60 * 1_000L
        private const val BANGUMI_MEMORY_CACHE_MAX = 64

        private val bangumiCacheMutex = Mutex()
        private val bangumiCache = object : LinkedHashMap<Pair<String, Long>, CachedBangumi>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Long>, CachedBangumi>?): Boolean =
                size > BANGUMI_MEMORY_CACHE_MAX
        }
    }
}
