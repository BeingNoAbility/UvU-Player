package io.github.beingnoability.uvuplayer.bangumi

import io.github.beingnoability.uvuplayer.core.network.APP_USER_AGENT
import io.github.beingnoability.uvuplayer.core.network.createStrictHttpClient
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

interface BangumiCatalog {
    /** 网关中性短路由不暴露 `/v0/subjects/{id}/subjects`；官方与完整镜像支持续集关系图游走。 */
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
    private val httpClient: HttpClient = createStrictHttpClient(),
    private val baseUrl: String = "https://api.bgm.tv",
    private val gatewayEndpoint: BangumiGatewayEndpoint? = null,
) : BangumiCatalog {
    override val supportsRelatedSubjects: Boolean
        get() = gatewayEndpoint == null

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

        val gw = gatewayEndpoint
        val body = if (gw != null) {
            // 网关 POST /q 服务端固定注入 type=2（仅动画）
            if (BANGUMI_ANIME_TYPE !in allowedTypes) return emptyList()
            gw.searchSubjects(normalized, limit.coerceIn(1, MAX_SEARCH_LIMIT))
        } else {
            executeJson(
                path = "/v0/search/subjects",
                method = HttpMethod.Post,
                parameters = mapOf("limit" to limit.coerceIn(1, MAX_SEARCH_LIMIT).toString(), "offset" to "0"),
                requestBody = json.encodeToString(
                    BangumiSearchRequest.serializer(),
                    BangumiSearchRequest(
                        keyword = normalized,
                        sort = "match",
                        filter = BangumiSearchFilter(type = allowedTypes),
                    ),
                ),
            ) ?: return emptyList()
        }
        return json.decodeFromString(BangumiSearchResponse.serializer(), body).data
            .asSequence()
            .filter { it.type in allowedTypes }
            .map { it.toCandidate(BangumiCandidateSource.TITLE_SEARCH) }
            .toList()
    }

    override suspend fun getSubject(subjectId: Long): BangumiCandidate? {
        if (subjectId <= 0) return null
        val gw = gatewayEndpoint
        val body = if (gw != null) {
            gw.subject(subjectId, allowNotFound = true)
        } else {
            executeJson(path = "/v0/subjects/$subjectId", allowNotFound = true)
        } ?: return null
        val subject = json.decodeFromString(BangumiSubjectDto.serializer(), body)
        return subject.takeIf { it.type in SUPPORTED_SUBJECT_TYPES }
            ?.toCandidate(BangumiCandidateSource.ID_LOOKUP)
    }

    override suspend fun getRelatedSubjects(subjectId: Long): List<BangumiRelatedSubject> {
        if (subjectId <= 0L || gatewayEndpoint != null) return emptyList()
        synchronized(relatedCacheLock) {
            relatedCache[subjectId]?.let { return it }
        }
        val body = executeJson(path = "/v0/subjects/$subjectId/subjects", allowNotFound = true) ?: return emptyList()
        val items = json.decodeFromString(ListSerializer(BangumiRelatedSubjectDto.serializer()), body)
            .filter { it.id > 0L && it.type in SUPPORTED_SUBJECT_TYPES }
            .map { dto ->
                BangumiRelatedSubject(
                    id = dto.id,
                    type = dto.type,
                    name = dto.name,
                    nameCn = dto.name_cn,
                    relation = dto.relation,
                )
            }
        synchronized(relatedCacheLock) {
            relatedCache[subjectId] = items
        }
        return items
    }

    private suspend fun executeJson(
        path: String,
        method: HttpMethod = HttpMethod.Get,
        parameters: Map<String, String> = emptyMap(),
        requestBody: String? = null,
        allowNotFound: Boolean = false,
    ): String? = httpClient.prepareRequest(baseUrl.trimEnd('/') + path) {
        this.method = method
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        header(HttpHeaders.UserAgent, USER_AGENT)
        parameters.forEach { (name, value) -> parameter(name, value) }
        requestBody?.let {
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(it)
        }
    }.execute { response ->
        if (allowNotFound && response.status.value == 404) {
            response.bodyAsChannel().cancel(null)
            return@execute null
        }
        if (!response.status.isSuccess()) {
            val status = response.status.value
            val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            response.bodyAsChannel().cancel(null)
            if (status == 429) {
                throw BangumiRateLimitException(retryAfter)
            }
            throw BangumiApiException("Bangumi HTTP $status")
        }
        readLimitedJson(response.bodyAsChannel())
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

    private companion object {
        const val USER_AGENT = APP_USER_AGENT
        const val MAX_SEARCH_LIMIT = 20
        const val MAX_KEYWORD_LENGTH = 120
        const val MAX_RELATED_CACHE_ENTRIES = 64
        const val BANGUMI_ANIME_TYPE = 2
        const val BANGUMI_REAL_TYPE = 6
        val SUPPORTED_SUBJECT_TYPES = setOf(BANGUMI_ANIME_TYPE, BANGUMI_REAL_TYPE)
    }
}

open class BangumiApiException(message: String) : Exception(message)

class BangumiRateLimitException(val retryAfterSeconds: Long? = null) :
    BangumiApiException("Bangumi HTTP 429")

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
    if (total > limit) throw BangumiApiException("Bangumi 响应超过大小上限")
    bytes.copyOf(total).decodeToString()
} finally {
    channel.cancel(null)
}

private const val DEFAULT_JSON_LIMIT_BYTES = 1024 * 1024
private const val INITIAL_JSON_BUFFER_BYTES = 32 * 1024
