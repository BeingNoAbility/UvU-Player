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
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

interface BangumiCatalog {
    /** 网关中性短路由不暴露 `/v0/subjects/{id}/subjects`；官方、完整镜像与未冷却的官方桥接支持续集关系图游走。 */
    val supportsRelatedSubjects: Boolean get() = true

    suspend fun search(keyword: String, limit: Int = 20): List<BangumiCandidate>

    suspend fun search(
        keyword: String,
        limit: Int = 20,
        types: List<Int>,
    ): List<BangumiCandidate> = search(keyword, limit)

    suspend fun getSubject(subjectId: Long): BangumiCandidate?

    suspend fun getRelatedSubjects(subjectId: Long): List<BangumiRelatedSubject> = emptyList()
}

class BangumiCatalogApi(
    private val httpClient: HttpClient,
    private val baseUrl: String = "https://api.bgm.tv",
    private val gatewayEndpoint: BangumiGatewayEndpoint? = null,
    private val officialFallbackBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
    private val officialBridgeTimeoutMs: Long = DEFAULT_OFFICIAL_BRIDGE_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_JSON_API_TIMEOUT_MS,
    private val nextApiFallbackBaseUrl: String? = null,
) : BangumiCatalog {
    /** 仅当 `gatewayEndpoint != null`（即 `preset == GATEWAY`）时启用官方回落与短超时官方桥接；`CUSTOM` 镜像绝不触发。 */
    private val allowGatewayFallback: Boolean
        get() = gatewayEndpoint != null

    override val supportsRelatedSubjects: Boolean
        get() = gatewayEndpoint == null || !BangumiGatewayRequestGate.isOfficialBridgeOnCooldown()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val relatedCacheLock = Any()
    private val relatedCache = object : LinkedHashMap<Long, List<BangumiRelatedSubject>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<BangumiRelatedSubject>>?): Boolean =
            size > MAX_RELATED_CACHE_ENTRIES
    }

    override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> =
        search(keyword, limit, types = listOf(BANGUMI_ANIME_TYPE))

    override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> {
        val normalized = keyword.trim().take(MAX_KEYWORD_LENGTH)
        if (normalized.isEmpty()) return emptyList()
        val allowedTypes = types.filter { it in SUPPORTED_SUBJECT_TYPES }.distinct().ifEmpty { listOf(BANGUMI_ANIME_TYPE) }
        val clampedLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)

        val gw = gatewayEndpoint
        return if (gw != null) {
            if (BANGUMI_ANIME_TYPE !in allowedTypes) {
                // 网关 POST /q 仅支持 type=2；对纯 type=6 真人剧按需走短超时官方桥接（失败冷却 5 分钟）
                executeOfficialBridgeSearch(normalized, clampedLimit, allowedTypes)
            } else {
                executeWithGatewayFailover(
                    gatewayCall = { wasHalfOpen ->
                        decodeV0SearchCandidates(
                            gw.searchSubjects(normalized, clampedLimit, wasHalfOpenProbe = wasHalfOpen),
                            allowedTypes,
                        )
                    },
                    officialFallbackCall = {
                        executeSearchOfficialWithNextFallback(officialFallbackBaseUrl, normalized, clampedLimit, allowedTypes)
                    },
                )
            }
        } else {
            executeSearchOfficialWithNextFallback(baseUrl, normalized, clampedLimit, allowedTypes)
        }
    }

    override suspend fun getSubject(subjectId: Long): BangumiCandidate? {
        if (subjectId <= 0) return null
        val gw = gatewayEndpoint
        return if (gw != null) {
            executeWithGatewayFailover(
                gatewayCall = { wasHalfOpen ->
                    gw.subject(subjectId, allowNotFound = true, wasHalfOpenProbe = wasHalfOpen)
                        ?.let(::decodeV0SubjectCandidate)
                },
                officialFallbackCall = {
                    executeSubjectOfficialWithNextFallback(officialFallbackBaseUrl, subjectId)
                },
            )
        } else {
            executeSubjectOfficialWithNextFallback(baseUrl, subjectId)
        }
    }

    override suspend fun getRelatedSubjects(subjectId: Long): List<BangumiRelatedSubject> {
        if (subjectId <= 0L) return emptyList()
        synchronized(relatedCacheLock) {
            relatedCache[subjectId]?.let { return it }
        }
        val body = if (allowGatewayFallback) {
            if (BangumiGatewayRequestGate.isOfficialBridgeOnCooldown() || BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                return emptyList()
            }
            try {
                val res = withTimeoutOrNull(officialBridgeTimeoutMs) {
                    JsonResponse(
                        executeJson(
                            targetBaseUrl = officialFallbackBaseUrl,
                            path = "/v0/subjects/$subjectId/subjects",
                            allowNotFound = true,
                        ),
                    )
                }
                if (res == null) {
                    BangumiGatewayRequestGate.recordOfficialBridgeFailure()
                    return emptyList()
                }
                res.body
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                BangumiGatewayRequestGate.recordOfficialBridgeFailure()
                return emptyList()
            }
        } else {
            executeJson(targetBaseUrl = baseUrl, path = "/v0/subjects/$subjectId/subjects", allowNotFound = true)
        } ?: return emptyList()
        val items = json.decodeFromString(ListSerializer(BangumiRelatedSubjectDto.serializer()), body)
            .filter { it.id > 0L && it.type in SUPPORTED_SUBJECT_TYPES }
            .map { dto ->
                BangumiRelatedSubject(
                    id = dto.id,
                    type = dto.type,
                    name = dto.name,
                    nameCn = dto.name_cn,
                    relation = dto.relation,
                    date = dto.date?.takeIf { it.isNotBlank() },
                )
            }
        synchronized(relatedCacheLock) {
            relatedCache[subjectId] = items
        }
        return items
    }

    private suspend fun executeOfficialBridgeSearch(
        keyword: String,
        limit: Int,
        allowedTypes: List<Int>,
    ): List<BangumiCandidate> {
        if (BangumiGatewayRequestGate.isOfficialBridgeOnCooldown() || BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
            return emptyList()
        }
        return try {
            val res = withTimeoutOrNull(officialBridgeTimeoutMs) {
                executeSearchOfficialWithNextFallback(officialFallbackBaseUrl, keyword, limit, allowedTypes)
            }
            if (res == null) {
                BangumiGatewayRequestGate.recordOfficialBridgeFailure()
                emptyList()
            } else {
                res
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            BangumiGatewayRequestGate.recordOfficialBridgeFailure()
            emptyList()
        }
    }

    private suspend fun <T> executeWithGatewayFailover(
        gatewayCall: suspend (wasHalfOpenProbe: Boolean) -> T,
        officialFallbackCall: suspend () -> T,
    ): T {
        val permit = BangumiGatewayRequestGate.acquireGatewayRoutePermit()
        if (permit == GatewayRoutePermit.OPEN_SKIP) {
            if (BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                throw BangumiBothPathsUnavailableException()
            }
            return runOfficialFallback(officialFallbackCall, markGatewayDegradedOnSuccess = false)
        }
        val wasHalfOpen = permit == GatewayRoutePermit.HALF_OPEN_PROBE
        return try {
            gatewayCall(wasHalfOpen)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            if (!isGatewayFallbackTrigger(err)) {
                if (BangumiGatewayRequestGate.isGatewayCircuitOpen() && BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    throw BangumiBothPathsUnavailableException()
                }
                throw err
            }
            runOfficialFallback(officialFallbackCall, markGatewayDegradedOnSuccess = true)
        }
    }

    private suspend fun <T> runOfficialFallback(
        officialFallbackCall: suspend () -> T,
        markGatewayDegradedOnSuccess: Boolean,
    ): T = try {
        val result = officialFallbackCall()
        BangumiGatewayRequestGate.recordOfficialFallbackSuccess()
        if (markGatewayDegradedOnSuccess) {
            BangumiGatewayRequestGate.recordGatewayConfirmedDegradedByOfficialSuccess()
        }
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fallbackErr: Throwable) {
        if (fallbackErr !is BangumiApiException ||
            fallbackErr is BangumiRateLimitException ||
            (fallbackErr.statusCode ?: 0) >= 500
        ) {
            BangumiGatewayRequestGate.recordOfficialFallbackFailure()
        }
        throw fallbackErr
    }

    private suspend fun executeSearchOfficialWithNextFallback(
        v0BaseUrl: String,
        keyword: String,
        limit: Int,
        allowedTypes: List<Int>,
    ): List<BangumiCandidate> {
        val nextBase = nextApiFallbackBaseUrl
        if (nextBase == null) {
            val body = executeSearchOnBase(v0BaseUrl, keyword, limit, allowedTypes) ?: return emptyList()
            return decodeV0SearchCandidates(body, allowedTypes)
        }
        if (BangumiGatewayRequestGate.isOfficialV0OnCooldown()) {
            return executeNextSearch(nextBase, keyword, limit, allowedTypes)
        }
        return try {
            val body = executeSearchOnBase(
                targetBaseUrl = v0BaseUrl,
                keyword = keyword,
                limit = limit,
                allowedTypes = allowedTypes,
                timeoutOverrideMs = minOf(requestTimeoutMs, OFFICIAL_V0_PRIMARY_TIMEOUT_MS),
            ) ?: return emptyList()
            BangumiGatewayRequestGate.recordOfficialV0Success()
            decodeV0SearchCandidates(body, allowedTypes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: kotlinx.serialization.SerializationException) {
            throw e
        } catch (err: Throwable) {
            if (err is BangumiApiException &&
                err !is BangumiRateLimitException &&
                (err.statusCode ?: 0) in 400..499
            ) {
                throw err
            }
            BangumiGatewayRequestGate.recordOfficialV0Failure()
            executeNextSearch(nextBase, keyword, limit, allowedTypes)
        }
    }

    private suspend fun executeSubjectOfficialWithNextFallback(
        v0BaseUrl: String,
        subjectId: Long,
    ): BangumiCandidate? {
        val nextBase = nextApiFallbackBaseUrl
        if (nextBase == null) {
            val body = executeJson(targetBaseUrl = v0BaseUrl, path = "/v0/subjects/$subjectId", allowNotFound = true) ?: return null
            return decodeV0SubjectCandidate(body)
        }
        if (BangumiGatewayRequestGate.isOfficialV0OnCooldown()) {
            return executeNextSubject(nextBase, subjectId)
        }
        return try {
            val body = executeJson(
                targetBaseUrl = v0BaseUrl,
                path = "/v0/subjects/$subjectId",
                allowNotFound = true,
                timeoutOverrideMs = minOf(requestTimeoutMs, OFFICIAL_V0_PRIMARY_TIMEOUT_MS),
            )
            BangumiGatewayRequestGate.recordOfficialV0Success()
            body?.let(::decodeV0SubjectCandidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: kotlinx.serialization.SerializationException) {
            throw e
        } catch (err: Throwable) {
            if (err is BangumiApiException &&
                err !is BangumiRateLimitException &&
                (err.statusCode ?: 0) in 400..499
            ) {
                throw err
            }
            BangumiGatewayRequestGate.recordOfficialV0Failure()
            executeNextSubject(nextBase, subjectId)
        }
    }

    private fun decodeV0SearchCandidates(body: String, allowedTypes: List<Int>): List<BangumiCandidate> =
        json.decodeFromString(BangumiSearchResponse.serializer(), body).data
            .asSequence()
            .filter { it.type in allowedTypes }
            .map { it.toCandidate(BangumiCandidateSource.TITLE_SEARCH) }
            .toList()

    private fun decodeV0SubjectCandidate(body: String): BangumiCandidate? {
        val subject = json.decodeFromString(BangumiSubjectDto.serializer(), body)
        return subject.takeIf { it.type in SUPPORTED_SUBJECT_TYPES }
            ?.toCandidate(BangumiCandidateSource.ID_LOOKUP)
    }

    private suspend fun executeNextSearch(
        nextBaseUrl: String,
        keyword: String,
        limit: Int,
        allowedTypes: List<Int>,
    ): List<BangumiCandidate> {
        val body = executeJson(
            targetBaseUrl = nextBaseUrl,
            path = "/search/subjects",
            method = HttpMethod.Post,
            parameters = mapOf("limit" to limit.toString(), "offset" to "0"),
            requestBody = json.encodeToString(
                BangumiSearchRequest.serializer(),
                BangumiSearchRequest(
                    keyword = keyword,
                    sort = "match",
                    filter = BangumiSearchFilter(type = allowedTypes),
                ),
            ),
        ) ?: return emptyList()
        return json.decodeFromString(BangumiNextSearchResponse.serializer(), body).data
            .asSequence()
            .filter { it.type in allowedTypes }
            .map { it.toCandidate(BangumiCandidateSource.TITLE_SEARCH) }
            .toList()
    }

    private suspend fun executeNextSubject(
        nextBaseUrl: String,
        subjectId: Long,
    ): BangumiCandidate? {
        val body = executeJson(
            targetBaseUrl = nextBaseUrl,
            path = "/subjects/$subjectId",
            allowNotFound = true,
        ) ?: return null
        val subject = json.decodeFromString(BangumiNextSubjectDto.serializer(), body)
        return subject.takeIf { it.type in SUPPORTED_SUBJECT_TYPES }
            ?.toCandidate(BangumiCandidateSource.ID_LOOKUP)
    }

    private suspend fun executeSearchOnBase(
        targetBaseUrl: String,
        keyword: String,
        limit: Int,
        allowedTypes: List<Int>,
        timeoutOverrideMs: Long = requestTimeoutMs,
    ): String? = executeJson(
        targetBaseUrl = targetBaseUrl,
        path = "/v0/search/subjects",
        method = HttpMethod.Post,
        parameters = mapOf("limit" to limit.toString(), "offset" to "0"),
        requestBody = json.encodeToString(
            BangumiSearchRequest.serializer(),
            BangumiSearchRequest(
                keyword = keyword,
                sort = "match",
                filter = BangumiSearchFilter(type = allowedTypes),
            ),
        ),
        timeoutOverrideMs = timeoutOverrideMs,
    )

    private data class JsonResponse(val body: String?)

    private suspend fun executeJson(
        targetBaseUrl: String,
        path: String,
        method: HttpMethod = HttpMethod.Get,
        parameters: Map<String, String> = emptyMap(),
        requestBody: String? = null,
        allowNotFound: Boolean = false,
        timeoutOverrideMs: Long = requestTimeoutMs,
    ): String? {
        val result = withTimeoutOrNull(timeoutOverrideMs) {
            httpClient.prepareRequest(targetBaseUrl.trimEnd('/') + path) {
                this.method = method
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                header(HttpHeaders.UserAgent, USER_AGENT)
                // 严禁向 OFFICIAL/CUSTOM 发送 X-API-Key
                parameters.forEach { (name, value) -> parameter(name, value) }
                requestBody?.let {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(it)
                }
            }.execute { response ->
                if (allowNotFound && response.status.value == 404) {
                    response.bodyAsChannel().cancel(null)
                    return@execute JsonResponse(null)
                }
                if (!response.status.isSuccess()) {
                    val status = response.status.value
                    val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                    response.bodyAsChannel().cancel(null)
                    if (status == 429) {
                        throw BangumiRateLimitException(retryAfter)
                    }
                    throw BangumiApiException("Bangumi HTTP $status", statusCode = status)
                }
                JsonResponse(readLimitedJson(response.bodyAsChannel()))
            }
        } ?: throw BangumiRequestTimeoutException(timeoutOverrideMs)
        return result.body
    }

    private fun isGatewayFallbackTrigger(err: Throwable): Boolean {
        val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
        val triggerable = when (err) {
            is BangumiGatewayTimeoutException -> true
            is BangumiRateLimitException -> circuitOpen
            is BangumiGatewayHttpException -> err.statusCode >= 500 || (err.statusCode == 429 && circuitOpen)
            is BangumiApiException -> false
            is kotlinx.serialization.SerializationException -> false
            else -> true
        }
        if (!triggerable) return false
        if (BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) return false
        // 官方桥接已确认处于大陆不可达冷却窗且网关尚未熔断时，避免首错内联回退白等完整超时
        if (!circuitOpen && BangumiGatewayRequestGate.isOfficialBridgeOnCooldown()) return false
        return true
    }

    private fun BangumiSubjectDto.toCandidate(source: BangumiCandidateSource): BangumiCandidate =
        BangumiCandidate(
            subjectId = id,
            title = name_cn.takeIf { it.isNotBlank() } ?: name,
            originalTitle = name.takeIf { it.isNotBlank() && it != name_cn },
            date = date,
            type = type,
            episodeCount = total_episodes ?: eps,
            sources = setOf(source),
            platform = platform?.takeIf { it.isNotBlank() },
            ratingTotal = rating?.total?.takeIf { it >= 0 },
        )

    private fun BangumiNextSubjectDto.toCandidate(source: BangumiCandidateSource): BangumiCandidate {
        val resolvedNameCn = nameCN.ifBlank { name_cn }
        val resolvedDate = airtime?.date?.takeIf { it.isNotBlank() } ?: extractDateFromNextInfo(info)
        val resolvedEps = eps?.takeIf { it > 0 } ?: extractEpisodeCountFromNextInfo(info)
        val resolvedPlatform = platform?.type?.takeIf { it.isNotBlank() }
            ?: platform?.typeCN?.takeIf { it.isNotBlank() }
        return BangumiCandidate(
            subjectId = id,
            title = resolvedNameCn.takeIf { it.isNotBlank() } ?: name,
            originalTitle = name.takeIf { it.isNotBlank() && it != resolvedNameCn },
            date = resolvedDate,
            type = type,
            episodeCount = resolvedEps,
            sources = setOf(source),
            platform = resolvedPlatform,
            ratingTotal = rating?.total?.takeIf { it >= 0 },
        )
    }

    private companion object {
        const val USER_AGENT = UVU_PLUGIN_USER_AGENT
        const val MAX_SEARCH_LIMIT = 20
        const val MAX_KEYWORD_LENGTH = 120
        const val MAX_RELATED_CACHE_ENTRIES = 64
        const val DEFAULT_OFFICIAL_BRIDGE_TIMEOUT_MS = 3_000L
        const val DEFAULT_JSON_API_TIMEOUT_MS = 12_000L
        const val OFFICIAL_V0_PRIMARY_TIMEOUT_MS = 5_000L
        const val BANGUMI_ANIME_TYPE = 2
        const val BANGUMI_REAL_TYPE = 6
        val SUPPORTED_SUBJECT_TYPES = setOf(BANGUMI_ANIME_TYPE, BANGUMI_REAL_TYPE)
        val NEXT_INFO_ISO_DATE_REGEX = Regex("""\b(\d{4}-\d{2}-\d{2})\b""")
        val NEXT_INFO_CN_DATE_REGEX = Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日""")
        val NEXT_INFO_EPS_REGEX = Regex("""(?:^|/\s*)(\d{1,4})\s*话""")

        fun extractDateFromNextInfo(info: String?): String? {
            if (info.isNullOrBlank()) return null
            NEXT_INFO_ISO_DATE_REGEX.find(info)?.groupValues?.getOrNull(1)?.let { return it }
            val cn = NEXT_INFO_CN_DATE_REGEX.find(info) ?: return null
            val y = cn.groupValues[1]
            val m = cn.groupValues[2].padStart(2, '0')
            val d = cn.groupValues[3].padStart(2, '0')
            return "$y-$m-$d"
        }

        fun extractEpisodeCountFromNextInfo(info: String?): Int? {
            if (info.isNullOrBlank()) return null
            return NEXT_INFO_EPS_REGEX.find(info)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        }
    }
}

open class BangumiApiException(
    message: String,
    open val statusCode: Int? = null,
) : Exception(message)

class BangumiRateLimitException(val retryAfterSeconds: Long? = null) :
    BangumiApiException(
        message = retryAfterSeconds?.let { "Bangumi HTTP 429 (${it}s)" } ?: "Bangumi HTTP 429",
        statusCode = 429,
    )

@Serializable
private data class BangumiSearchFilter(
    val type: List<Int>,
)

@Serializable
private data class BangumiSearchRequest(
    val keyword: String,
    val sort: String,
    val filter: BangumiSearchFilter,
)

@Serializable
private data class BangumiSearchResponse(
    val data: List<BangumiSubjectDto> = emptyList(),
)

@Serializable
private data class BangumiRatingDto(
    val total: Int? = null,
)

@Serializable
private data class BangumiSubjectDto(
    val id: Long,
    val type: Int,
    val name: String = "",
    val name_cn: String = "",
    val date: String? = null,
    val eps: Int? = null,
    val total_episodes: Int? = null,
    val platform: String? = null,
    val rating: BangumiRatingDto? = null,
)

@Serializable
private data class BangumiRelatedSubjectDto(
    val id: Long = 0L,
    val type: Int = 0,
    val name: String = "",
    val name_cn: String = "",
    val relation: String = "",
    val date: String? = null,
)

@Serializable
private data class BangumiNextSearchResponse(
    val data: List<BangumiNextSubjectDto> = emptyList(),
)

@Serializable
private data class BangumiNextAirtimeDto(
    val date: String? = null,
)

@Serializable
private data class BangumiNextPlatformDto(
    val type: String? = null,
    val typeCN: String? = null,
)

@Serializable
private data class BangumiNextSubjectDto(
    val id: Long,
    val type: Int,
    val name: String = "",
    val nameCN: String = "",
    val name_cn: String = "",
    val airtime: BangumiNextAirtimeDto? = null,
    val info: String? = null,
    val eps: Int? = null,
    val platform: BangumiNextPlatformDto? = null,
    val rating: BangumiRatingDto? = null,
)

internal suspend fun readLimitedJson(
    channel: ByteReadChannel,
    limit: Int = DEFAULT_JSON_LIMIT_BYTES,
): String = try {
    require(limit in 1 until Int.MAX_VALUE)
    var bytes = ByteArray(INITIAL_JSON_BUFFER_BYTES.coerceAtMost(limit + 1))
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
    if (total > limit) throw BangumiApiException("Bangumi response exceeded size limit")
    bytes.copyOf(total).decodeToString()
} finally {
    channel.cancel(null)
}

private const val DEFAULT_JSON_LIMIT_BYTES = 1024 * 1024
private const val INITIAL_JSON_BUFFER_BYTES = 32 * 1024
