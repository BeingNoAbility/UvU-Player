package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.core.network.APP_USER_AGENT
import io.github.beingnoability.uvuplayer.core.network.createStrictHttpClient
import io.github.beingnoability.uvuplayer.danmaku.dandanplaySignature
import io.github.beingnoability.uvuplayer.plugin.internal.pluginTimeMillis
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

open class DandanplayHttpException(
    val statusCode: Int,
    val retryAfterSeconds: Long? = null,
    message: String = "dandanplay HTTP $statusCode",
) : RuntimeException(message)

class DandanplayApi(
    private val appId: String = "",
    private val appSecret: String = "",
    private val httpClient: HttpClient = createStrictHttpClient(),
    private val baseUrl: String = "https://api.dandanplay.net",
    private val proxyApiKey: String? = null,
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
            val ua = if (isBuiltInGateway) DandanplayProxyConfig.userAgent() else APP_USER_AGENT
            return mapOf(
                "Authorization" to "Bearer $proxyApiKey",
                "Accept" to "application/json",
                "User-Agent" to ua,
            )
        }
        val ts = pluginTimeMillis() / 1000
        return mapOf(
            "X-AppId" to appId,
            "X-Timestamp" to ts.toString(),
            "X-Signature" to dandanplaySignature(appId, ts, path, appSecret),
            "Accept" to "application/json",
            "User-Agent" to APP_USER_AGENT,
        )
    }

    private suspend fun get(path: String, query: String = ""): String {
        val url = baseUrl + path + if (query.isEmpty()) "" else "?$query"
        return execute(path, url, HttpMethod.Get)
    }

    private suspend fun post(path: String, body: String): String {
        return execute(path, baseUrl + path, HttpMethod.Post, body)
    }

    private suspend fun execute(path: String, url: String, method: HttpMethod, body: String? = null): String {
        val maxAttempts = if (useProxy) 2 else 1
        var attempt = 0
        while (true) {
            attempt++
            var retryDelayMs: Long? = null
            val result = httpClient.prepareRequest(url) {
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
                    retryDelayMs = sec * 1_000L
                    null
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
                        message = "dandanplay HTTP $status: ${redactDandanErrorBody(errorBody).take(300)}",
                    )
                } else {
                    readLimitedBody(response.bodyAsChannel(), JSON_RESPONSE_LIMIT_BYTES)
                }
            }
            if (result != null) return result
            delay(retryDelayMs ?: 1_000L)
        }
    }

    private fun redactDandanErrorBody(raw: String): String = raw
        .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\s,;\\\"']+"), "$1<redacted>")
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
        if (total > limit) throw RuntimeException("dandanplay 响应超过大小上限")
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

    private data class CachedBangumi(
        val response: DandanplayBangumiResponse,
        val expiresAtMs: Long,
    )

    suspend fun bangumi(animeId: Long): DandanplayBangumiResponse {
        val cacheKey = baseUrl.trimEnd('/') to animeId
        val now = pluginTimeMillis()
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
                bangumiCache[cacheKey] = CachedBangumi(parsed, pluginTimeMillis() + BANGUMI_MEMORY_CACHE_TTL_MS)
            }
        }
        return parsed
    }

    suspend fun shin(): DandanplayShinResponse {
        val body = get("/api/v2/bangumi/shin")
        return json.decodeFromString(DandanplayShinResponse.serializer(), body)
    }

    fun resolveResourceUrl(value: String?): String? {
        val target = value?.trim().orEmpty()
        if (target.isEmpty()) return null
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            return target
        }
        val scheme = baseUrl.substringBefore("://", missingDelimiterValue = "https")
        if (target.startsWith("//")) return "$scheme:$target"
        return baseUrl.trimEnd('/') + "/" + target.trimStart('/')
    }

    private companion object {
        const val JSON_RESPONSE_LIMIT_BYTES = 4 * 1024 * 1024
        const val ERROR_RESPONSE_LIMIT_BYTES = 16 * 1024
        const val INITIAL_RESPONSE_BUFFER_BYTES = 32 * 1024
        const val BANGUMI_MEMORY_CACHE_TTL_MS = 10 * 60 * 1_000L
        const val BANGUMI_MEMORY_CACHE_MAX = 64

        val bangumiCacheMutex = Mutex()
        val bangumiCache = object : LinkedHashMap<Pair<String, Long>, CachedBangumi>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Long>, CachedBangumi>?): Boolean =
                size > BANGUMI_MEMORY_CACHE_MAX
        }
    }
}
