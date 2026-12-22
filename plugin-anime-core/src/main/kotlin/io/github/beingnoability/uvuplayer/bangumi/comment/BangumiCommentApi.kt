package io.github.beingnoability.uvuplayer.bangumi.comment

import io.github.beingnoability.uvuplayer.bangumi.BangumiApiException
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayEndpoint
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayHttpException
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayRequestGate
import io.github.beingnoability.uvuplayer.bangumi.BangumiRateLimitException
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.isAllowedBangumiAvatarUrl
import io.github.beingnoability.uvuplayer.bangumi.readLimitedJson
import io.github.beingnoability.uvuplayer.core.network.APP_USER_AGENT
import io.github.beingnoability.uvuplayer.core.network.createStrictHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

data class BangumiEpisodeCommentsPayload(
    val comments: List<BangumiEpisodeCommentDto>,
    val usedOfficialFallback: Boolean = false,
)

interface BangumiCommentTransport {
    suspend fun getEpisodes(subjectId: Long, limit: Int, offset: Int): BangumiEpisodesDto
    suspend fun getEpisodeComments(episodeId: Long): List<BangumiEpisodeCommentDto>
    suspend fun getEpisodeCommentsWithSource(episodeId: Long): BangumiEpisodeCommentsPayload =
        BangumiEpisodeCommentsPayload(getEpisodeComments(episodeId), usedOfficialFallback = false)
}

class BangumiCommentApi(
    private val httpClient: HttpClient = createStrictHttpClient(),
    private val officialBaseUrl: String = "https://api.bgm.tv",
    private val nextBaseUrl: String = "https://next.bgm.tv/p1",
    private val limits: BangumiCommentResponseLimits = BangumiCommentResponseLimits(),
    private val gatewayEndpoint: BangumiGatewayEndpoint? = null,
    private val fallbackOfficialApiUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
    private val fallbackOfficialNextUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
) : BangumiCommentTransport {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private fun canInlineOfficialFallback(circuitOpen: Boolean): Boolean =
        circuitOpen || !BangumiGatewayRequestGate.isOfficialBridgeOnCooldown()

    override suspend fun getEpisodes(subjectId: Long, limit: Int, offset: Int): BangumiEpisodesDto {
        require(subjectId > 0)
        val gw = gatewayEndpoint
        if (gw != null) {
            if (BangumiGatewayRequestGate.isGatewayCircuitOpen()) {
                return fetchEpisodesDirect(fallbackOfficialApiUrl, subjectId, limit, offset)
            }
            val body = try {
                gw.episodes(
                    subjectId = subjectId,
                    limit = limit.coerceIn(1, GATEWAY_MAX_EPISODE_PAGE_SIZE),
                    offset = offset.coerceAtLeast(0),
                    maxBytes = limits.episodeIndexBytes,
                    type = -1,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: BangumiGatewayHttpException) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if ((e.statusCode >= 500 || (e.statusCode == 429 && circuitOpen)) && canInlineOfficialFallback(circuitOpen)) {
                    return fetchEpisodesDirect(fallbackOfficialApiUrl, subjectId, limit, offset)
                }
                val msg = if (e.statusCode == 429 && e.retryAfterSeconds != null) {
                    "Bangumi HTTP 429 (${e.retryAfterSeconds}s)"
                } else {
                    e.message ?: "Bangumi HTTP ${e.statusCode}"
                }
                throw BangumiCommentApiException(e.statusCode, msg)
            } catch (e: BangumiRateLimitException) {
                if (BangumiGatewayRequestGate.isGatewayCircuitOpen()) {
                    return fetchEpisodesDirect(fallbackOfficialApiUrl, subjectId, limit, offset)
                }
                throw BangumiCommentApiException(429, e.message ?: "Bangumi HTTP 429")
            } catch (e: BangumiApiException) {
                throw e
            } catch (e: kotlinx.serialization.SerializationException) {
                throw e
            } catch (err: Throwable) {
                if (canInlineOfficialFallback(BangumiGatewayRequestGate.isGatewayCircuitOpen())) {
                    return fetchEpisodesDirect(fallbackOfficialApiUrl, subjectId, limit, offset)
                }
                throw err
            }
            return json.decodeFromString(BangumiEpisodesDto.serializer(), body)
        }
        return fetchEpisodesDirect(officialBaseUrl, subjectId, limit, offset)
    }

    private suspend fun fetchEpisodesDirect(
        base: String,
        subjectId: Long,
        limit: Int,
        offset: Int,
    ): BangumiEpisodesDto {
        val lim = limit.coerceIn(1, MAX_EPISODE_PAGE_SIZE)
        val body = execute(
            baseUrl = base,
            path = "/v0/episodes",
            parameters = mapOf(
                "subject_id" to subjectId.toString(),
                "limit" to lim.toString(),
                "offset" to offset.coerceAtLeast(0).toString(),
            ),
            maxBytes = limits.episodeIndexBytes,
        )
        return json.decodeFromString(BangumiEpisodesDto.serializer(), body)
    }

    override suspend fun getEpisodeComments(episodeId: Long): List<BangumiEpisodeCommentDto> =
        getEpisodeCommentsWithSource(episodeId).comments

    override suspend fun getEpisodeCommentsWithSource(episodeId: Long): BangumiEpisodeCommentsPayload {
        require(episodeId > 0)
        val gw = gatewayEndpoint
        if (gw != null) {
            if (BangumiGatewayRequestGate.isGatewayCircuitOpen()) {
                return BangumiEpisodeCommentsPayload(
                    comments = fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId),
                    usedOfficialFallback = true,
                )
            }
            val body = try {
                gw.episodeComments(episodeId, maxBytes = limits.episodeCommentsBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: BangumiGatewayHttpException) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if ((e.statusCode >= 500 || (e.statusCode == 429 && circuitOpen)) && canInlineOfficialFallback(circuitOpen)) {
                    return BangumiEpisodeCommentsPayload(
                        comments = fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId),
                        usedOfficialFallback = true,
                    )
                }
                val msg = if (e.statusCode == 429 && e.retryAfterSeconds != null) {
                    "Bangumi HTTP 429 (${e.retryAfterSeconds}s)"
                } else {
                    e.message ?: "Bangumi HTTP ${e.statusCode}"
                }
                throw BangumiCommentApiException(e.statusCode, msg)
            } catch (e: BangumiRateLimitException) {
                if (BangumiGatewayRequestGate.isGatewayCircuitOpen()) {
                    return BangumiEpisodeCommentsPayload(
                        comments = fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId),
                        usedOfficialFallback = true,
                    )
                }
                throw BangumiCommentApiException(429, e.message ?: "Bangumi HTTP 429")
            } catch (e: BangumiApiException) {
                throw e
            } catch (e: kotlinx.serialization.SerializationException) {
                throw e
            } catch (err: Throwable) {
                if (canInlineOfficialFallback(BangumiGatewayRequestGate.isGatewayCircuitOpen())) {
                    return BangumiEpisodeCommentsPayload(
                        comments = fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId),
                        usedOfficialFallback = true,
                    )
                }
                throw err
            }
            return BangumiEpisodeCommentsPayload(
                comments = json.decodeFromString(ListSerializer(BangumiEpisodeCommentDto.serializer()), body),
                usedOfficialFallback = false,
            )
        }
        return BangumiEpisodeCommentsPayload(
            comments = fetchEpisodeCommentsDirect(nextBaseUrl, episodeId),
            usedOfficialFallback = false,
        )
    }

    private suspend fun fetchEpisodeCommentsDirect(
        base: String,
        episodeId: Long,
    ): List<BangumiEpisodeCommentDto> {
        val body = execute(
            baseUrl = base,
            path = "/episodes/$episodeId/comments",
            maxBytes = limits.episodeCommentsBytes,
        )
        return json.decodeFromString(ListSerializer(BangumiEpisodeCommentDto.serializer()), body)
    }

    private suspend fun execute(
        baseUrl: String,
        path: String,
        parameters: Map<String, String> = emptyMap(),
        maxBytes: Int,
    ): String = httpClient.prepareGet(baseUrl.trimEnd('/') + path) {
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        header(HttpHeaders.UserAgent, USER_AGENT)
        // 严禁向 OFFICIAL/CUSTOM 附加 X-API-Key
        parameters.forEach { (name, value) -> parameter(name, value) }
    }.execute { response ->
        if (!response.status.isSuccess()) {
            response.bodyAsChannel().cancel(null)
            throw BangumiCommentApiException(response.status.value)
        }
        val contentType = response.headers[HttpHeaders.ContentType].orEmpty().lowercase()
        if (contentType.isNotBlank() && !contentType.startsWith(ContentType.Application.Json.toString())) {
            response.bodyAsChannel().cancel(null)
            throw BangumiCommentApiException(response.status.value, "Bangumi 返回了非 JSON 内容")
        }
        readLimitedJson(response.bodyAsChannel(), maxBytes)
    }

    private companion object {
        const val USER_AGENT = APP_USER_AGENT
        const val MAX_EPISODE_PAGE_SIZE = 200
        const val GATEWAY_MAX_EPISODE_PAGE_SIZE = 100
    }
}

data class BangumiCommentResponseLimits(
    val episodeIndexBytes: Int = 1024 * 1024,
    val episodeCommentsBytes: Int = 4 * 1024 * 1024,
)

class BangumiCommentApiException(
    val statusCode: Int,
    message: String = "Bangumi HTTP $statusCode",
) : Exception(message)

@Serializable
data class BangumiEpisodesDto(
    val data: List<BangumiEpisodeDto>,
    val total: Int,
    val limit: Int = 0,
    val offset: Int = 0,
)

@Serializable
data class BangumiEpisodeDto(
    val id: Long,
    val subject_id: Long,
    val type: Int,
    val ep: Double? = null,
    val sort: Double = Double.NaN,
    val name: String = "",
    val name_cn: String = "",
    val comment: Int = 0,
)

@Serializable
data class BangumiEpisodeCommentDto(
    val id: Long,
    val mainID: Long,
    val content: String,
    val creatorID: Long = 0,
    val createdAt: Long = 0,
    val replies: List<BangumiEpisodeReplyDto> = emptyList(),
    val user: BangumiUserDto? = null,
    val reactions: List<BangumiReactionDto> = emptyList(),
)

@Serializable
data class BangumiEpisodeReplyDto(
    val id: Long,
    val mainID: Long,
    val content: String,
    val relatedID: Long = 0,
    val creatorID: Long = 0,
    val createdAt: Long = 0,
    val user: BangumiUserDto? = null,
)

@Serializable
data class BangumiReactionDto(
    val value: Int = 0,
    val users: List<BangumiUserDto> = emptyList(),
)

@Serializable
data class BangumiUserDto(
    val id: Long = 0,
    val username: String = "",
    val nickname: String = "",
    val sign: String? = null,
    val avatar: BangumiAvatarDto? = null,
)

@Serializable
data class BangumiAvatarDto(
    val small: String? = null,
    val medium: String? = null,
    val large: String? = null,
)

internal fun BangumiUserDto.toAuthor(
    fallbackId: Long,
    allowedAvatarHosts: Set<String>,
): BangumiCommentAuthor = BangumiCommentAuthor(
    id = if (id > 0) id else fallbackId,
    username = username.take(MAX_AUTHOR_NAME_LENGTH),
    nickname = nickname.take(MAX_AUTHOR_NAME_LENGTH),
    signature = sign?.take(MAX_AUTHOR_SIGNATURE_LENGTH),
    avatarUrl = sequenceOf(avatar?.small, avatar?.medium, avatar?.large)
        .firstOrNull { isAllowedBangumiAvatarUrl(it, allowedAvatarHosts) },
)

internal fun BangumiEpisodeDto.toRef(): BangumiEpisodeRef = BangumiEpisodeRef(
    id = id,
    type = type,
    sort = sort,
    episodeNumber = ep,
    title = name_cn.ifBlank { name }.take(MAX_EPISODE_TITLE_LENGTH),
    commentCount = comment,
)

private const val MAX_AUTHOR_NAME_LENGTH = 80
private const val MAX_AUTHOR_SIGNATURE_LENGTH = 280
private const val MAX_EPISODE_TITLE_LENGTH = 200
