package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.IOException
import java.io.InputStream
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

/** 弹弹play 响应体超出安全字节上限（服务端健康，绝不记入熔断失败，供上层按需降级 `withRelated=false`）。 */
class DandanplayResponseTooLargeException(
    val limitBytes: Int,
) : IOException("dandanplay response exceeded $limitBytes byte limit")

/** 弹弹play 按 `baseUrl` 隔离的轻量熔断、Half-Open 单探针与 429 冷却门控。 */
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
        @Volatile var rateLimitUntilMs: Long = 0L,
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
            val expired = states.entries.firstOrNull { (_, st) ->
                !st.halfOpenProbeInFlight && now >= st.openUntilMs && now >= st.rateLimitUntilMs
            }
            val evictKey = expired?.key ?: states.keys.firstOrNull { states[it]?.halfOpenProbeInFlight != true }
            if (evictKey != null) states.remove(evictKey)
        }
        return states.computeIfAbsent(key) { EndpointState() }
    }

    suspend fun checkRateLimitRemainingSec(baseUrl: String): Long? = mutex.withLock {
        val st = states[normalizeKey(baseUrl)] ?: return@withLock null
        val rem = st.rateLimitUntilMs - clock()
        if (rem > 0L) ((rem + 999L) / 1_000L).coerceAtLeast(1L) else null
    }

    suspend fun recordRateLimit(baseUrl: String, retryAfterSeconds: Long?) {
        val sec = (retryAfterSeconds ?: DEFAULT_RATE_LIMIT_COOLDOWN_SEC)
            .coerceIn(1L, MAX_RATE_LIMIT_COOLDOWN_SEC)
        mutex.withLock {
            val st = stateForLocked(normalizeKey(baseUrl))
            val now = clock()
            st.rateLimitUntilMs = maxOf(st.rateLimitUntilMs, now + sec * 1_000L)
        }
    }

    /** 内置网关收到 401（旧版内置 Key 已轮换吊销）时立即开路，避免单次播放持续撞墙。 */
    suspend fun openCircuitForAuthRevoked(baseUrl: String) {
        mutex.withLock {
            val st = stateForLocked(normalizeKey(baseUrl))
            st.halfOpenProbeInFlight = false
            openCircuitLocked(st, clock())
        }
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

    /** 用户主动重试、切换线路或变更扩展代理后立即重置熔断与限流冷却。 */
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
    private const val DEFAULT_RATE_LIMIT_COOLDOWN_SEC = 5L
    private const val MAX_RATE_LIMIT_COOLDOWN_SEC = 60L
    val BACKOFF_SCHEDULE_MS = longArrayOf(60_000L, 120_000L)
}

class DandanplayApi(
    private val httpClient: HttpClient,
    private val appId: String = "",
    private val appSecret: String = "",
    private val baseUrl: String = OFFICIAL_BASE_URL,
    private val proxyApiKey: String? = null,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val commentResponseLimitBytes: Int = COMMENT_JSON_RESPONSE_LIMIT_BYTES,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val useGatewayBearer: Boolean get() = !proxyApiKey.isNullOrBlank()
    private val hasOfficialSigningCredentials: Boolean get() = appId.isNotBlank() && appSecret.isNotBlank()

    private fun authHeaders(path: String): Map<String, String> = buildMap {
        put(HttpHeaders.Accept, ContentType.Application.Json.toString())
        put(HttpHeaders.UserAgent, UVU_PLUGIN_USER_AGENT)
        when {
            useGatewayBearer -> put(HttpHeaders.Authorization, "Bearer $proxyApiKey")
            hasOfficialSigningCredentials -> {
                val ts = currentTimeMillis() / 1000
                put("X-AppId", appId)
                put("X-Timestamp", ts.toString())
                put("X-Signature", dandanplaySignature(appId, ts, path, appSecret))
            }
        }
    }

    private suspend fun <T> getJson(
        path: String,
        deserializer: DeserializationStrategy<T>,
        query: String = "",
        maxResponseBytes: Int = JSON_RESPONSE_LIMIT_BYTES,
    ): T {
        val url = baseUrl.trimEnd('/') + path + if (query.isEmpty()) "" else "?$query"
        val payload = execute(path, url, HttpMethod.Get, body = null, maxResponseBytes = maxResponseBytes)
        return decodeChunkedJson(deserializer, payload)
    }

    private suspend fun <T> postJson(
        path: String,
        body: String,
        deserializer: DeserializationStrategy<T>,
    ): T {
        val payload = execute(path, baseUrl.trimEnd('/') + path, HttpMethod.Post, body = body, maxResponseBytes = JSON_RESPONSE_LIMIT_BYTES)
        return decodeChunkedJson(deserializer, payload)
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T> decodeChunkedJson(
        deserializer: DeserializationStrategy<T>,
        payload: ChunkedBytes,
    ): T = ChunkedBytesInputStream(payload).use { stream ->
        json.decodeFromStream(deserializer, stream)
    }

    private suspend fun execute(
        path: String,
        url: String,
        method: HttpMethod,
        body: String? = null,
        maxResponseBytes: Int = JSON_RESPONSE_LIMIT_BYTES,
    ): ChunkedBytes {
        DandanplaySourceCircuitGate.checkRateLimitRemainingSec(baseUrl)?.let { remSec ->
            throw DandanplayHttpException(
                statusCode = 429,
                retryAfterSeconds = remSec,
                message = "dandanplay HTTP 429 (cooldown ${remSec}s)",
            )
        }
        val permit = DandanplaySourceCircuitGate.acquirePermit(baseUrl)
        if (permit == DandanplaySourceCircuitGate.Permit.OPEN_SKIP) {
            throw DandanplayCircuitOpenException()
        }
        val wasHalfOpen = permit == DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE
        var probeSettled = !wasHalfOpen
        val maxAttempts = if (useGatewayBearer && !wasHalfOpen) 2 else 1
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
                        handleResponse(response, attempt, maxAttempts, maxResponseBytes)
                    }
                } ?: throw DandanplayTimeoutException(requestTimeoutMs)
                if (outcome.payload != null) {
                    DandanplaySourceCircuitGate.recordSuccess(baseUrl, wasHalfOpen)
                    probeSettled = true
                    return outcome.payload
                }
                delay(outcome.retryDelayMs ?: 1_000L)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (tooLarge: DandanplayResponseTooLargeException) {
            throw tooLarge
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

    private suspend fun handleResponse(
        response: HttpResponse,
        attempt: Int,
        maxAttempts: Int,
        maxResponseBytes: Int,
    ): AttemptOutcome {
        val status = response.status.value
        if (!response.status.isSuccess()) {
            val headerSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            val errorBody = readLimitedErrorText(response.bodyAsChannel(), ERROR_RESPONSE_LIMIT_BYTES)
            val bodySec = if (status == 429) {
                RETRY_AFTER_JSON_REGEX.find(errorBody)?.groupValues?.getOrNull(1)?.toLongOrNull()
            } else {
                null
            }
            val retryAfterSec = headerSec ?: bodySec
            if (status == 429) {
                val isGatewayRateLimited = errorBody.contains("\"gateway_rate_limited\"")
                if (attempt < maxAttempts && !isGatewayRateLimited && retryAfterSec != null && retryAfterSec in 1L..SHORT_RETRY_MAX_SEC) {
                    return AttemptOutcome(payload = null, retryDelayMs = retryAfterSec * 1_000L)
                }
                DandanplaySourceCircuitGate.recordRateLimit(baseUrl, retryAfterSec)
            }
            throw DandanplayHttpException(
                statusCode = status,
                retryAfterSeconds = retryAfterSec,
                message = "dandanplay HTTP $status: ${redactErrorBody(errorBody).take(300)}",
            )
        }
        val declaredLen = response.headers[HttpHeaders.ContentLength]?.trim()?.toLongOrNull()
        if (declaredLen != null && declaredLen > maxResponseBytes.toLong()) {
            response.bodyAsChannel().cancel(null)
            throw DandanplayResponseTooLargeException(maxResponseBytes)
        }
        return AttemptOutcome(
            payload = readLimitedBytes(response.bodyAsChannel(), maxResponseBytes),
            retryDelayMs = null,
        )
    }

    private fun redactErrorBody(raw: String): String = raw
        .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\r\\n]+"), "$1<redacted>")
        .replace(Regex("(?i)((?:\\\"?(?:x-api-key|api[_-]?key|appsecret|proxyapikey|access[_-]?token|token|password)\\\"?)\\s*[:=]\\s*\\\"?)[^\\s,;&#\\\"']+"), "$1<redacted>")
        .replace(Regex("\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\\b"), "<redacted-key>")

    private suspend fun readLimitedErrorText(channel: ByteReadChannel, limit: Int): String = try {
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

    private suspend fun readLimitedBytes(channel: ByteReadChannel, limit: Int): ChunkedBytes = try {
        val chunks = ArrayList<ByteArray>()
        var total = 0
        var current = ByteArray(CHUNK_SIZE_BYTES.coerceAtMost(limit + 1))
        var filled = 0
        while (true) {
            if (filled == current.size) {
                chunks.add(current)
                val remainingAllowed = (limit + 1) - total
                if (remainingAllowed <= 0) break
                current = ByteArray(CHUNK_SIZE_BYTES.coerceAtMost(remainingAllowed))
                filled = 0
            }
            val read = channel.readAvailable(current, filled, current.size - filled)
            if (read <= 0) break
            filled += read
            total += read
            if (total > limit) {
                throw DandanplayResponseTooLargeException(limit)
            }
        }
        if (filled > 0) {
            chunks.add(current)
        }
        val lastLen = when {
            chunks.isEmpty() -> 0
            filled > 0 -> filled
            else -> chunks.last().size
        }
        ChunkedBytes(chunks = chunks, lastChunkLength = lastLen)
    } finally {
        channel.cancel(null)
    }

    suspend fun searchEpisodesByTmdb(tmdbId: Long): DandanplaySearchEpisodesResponse =
        getJson("/api/v2/search/episodes", DandanplaySearchEpisodesResponse.serializer(), "tmdbId=$tmdbId")

    suspend fun match(fileName: String, fileHash: String, fileSize: Long): DandanplayMatchResponse {
        val safeName = fileName.trim().take(MAX_MATCH_FILENAME_LENGTH)
        val safeHash = fileHash.trim()
        val safeSize = fileSize.coerceAtLeast(0L)
        val req = if (safeName.isNotEmpty()) {
            DandanplayMatchRequest(
                fileName = safeName,
                fileHash = safeHash,
                fileSize = safeSize,
                matchMode = "hashAndFileName",
            )
        } else if (MD5_HEX_32_REGEX.matches(safeHash)) {
            DandanplayMatchRequest(
                fileName = null,
                fileHash = safeHash,
                fileSize = safeSize,
                matchMode = "hashOnly",
            )
        } else {
            return DandanplayMatchResponse(isMatched = false)
        }
        return postJson(
            "/api/v2/match",
            json.encodeToString(DandanplayMatchRequest.serializer(), req),
            DandanplayMatchResponse.serializer(),
        )
    }

    suspend fun comment(episodeId: Long, withRelated: Boolean = true): DandanplayCommentResponse {
        val q = "withRelated=${if (withRelated) "true" else "false"}&chConvert=1"
        return getJson(
            path = "/api/v2/comment/$episodeId",
            deserializer = DandanplayCommentResponse.serializer(),
            query = q,
            maxResponseBytes = commentResponseLimitBytes,
        )
    }

    suspend fun searchAnime(keyword: String): DandanplaySearchAnimeResponse {
        val normalized = keyword.trim().take(MAX_SEARCH_KEYWORD_LENGTH)
        if (normalized.isEmpty()) return DandanplaySearchAnimeResponse(animes = emptyList())
        return getJson(
            path = "/api/v2/search/anime",
            deserializer = DandanplaySearchAnimeResponse.serializer(),
            query = "keyword=${normalized.encodeURLParameter()}",
        )
    }

    private class ChunkedBytes(
        val chunks: List<ByteArray>,
        val lastChunkLength: Int,
    )

    private class ChunkedBytesInputStream(
        private val payload: ChunkedBytes,
    ) : InputStream() {
        private var chunkIdx = 0
        private var offsetInChunk = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (chunkIdx < payload.chunks.size) {
                val chunk = payload.chunks[chunkIdx]
                val limit = if (chunkIdx == payload.chunks.lastIndex) payload.lastChunkLength else chunk.size
                val avail = limit - offsetInChunk
                if (avail <= 0) {
                    chunkIdx++
                    offsetInChunk = 0
                    continue
                }
                val toCopy = minOf(len, avail)
                System.arraycopy(chunk, offsetInChunk, b, off, toCopy)
                offsetInChunk += toCopy
                if (offsetInChunk >= limit) {
                    chunkIdx++
                    offsetInChunk = 0
                }
                return toCopy
            }
            return -1
        }
    }

    private data class AttemptOutcome(
        val payload: ChunkedBytes?,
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
        val parsed = getJson("/api/v2/bangumi/$animeId", DandanplayBangumiResponse.serializer())
        if (parsed.bangumi != null) {
            bangumiCacheMutex.withLock {
                bangumiCache[cacheKey] = CachedBangumi(parsed, currentTimeMillis() + BANGUMI_MEMORY_CACHE_TTL_MS)
            }
        }
        return parsed
    }

    companion object {
        const val OFFICIAL_BASE_URL = "https://api.dandanplay.net"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 12_000L
        const val COMMENT_JSON_RESPONSE_LIMIT_BYTES = 8 * 1024 * 1024
        private const val RETRY_EXTRA_BUDGET_MS = 5_000L
        private const val SHORT_RETRY_MAX_SEC = 3L
        private const val JSON_RESPONSE_LIMIT_BYTES = 4 * 1024 * 1024
        private const val ERROR_RESPONSE_LIMIT_BYTES = 16 * 1024
        private const val CHUNK_SIZE_BYTES = 64 * 1024
        private const val MAX_MATCH_FILENAME_LENGTH = 512
        private const val MAX_SEARCH_KEYWORD_LENGTH = 120
        private const val BANGUMI_MEMORY_CACHE_TTL_MS = 10 * 60 * 1_000L
        private const val BANGUMI_MEMORY_CACHE_MAX = 64
        private val RETRY_AFTER_JSON_REGEX = Regex(""""retryAfterSeconds"\s*:\s*(\d+)""")
        private val MD5_HEX_32_REGEX = Regex("^[0-9a-fA-F]{32}$")

        private val bangumiCacheMutex = Mutex()
        private val bangumiCache = object : LinkedHashMap<Pair<String, Long>, CachedBangumi>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Long>, CachedBangumi>?): Boolean =
                size > BANGUMI_MEMORY_CACHE_MAX
        }
    }
}
