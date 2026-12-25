package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.runtime.UVU_PLUGIN_USER_AGENT
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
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
    private val httpClient: HttpClient,
    private val officialBaseUrl: String = "https://api.bgm.tv",
    private val nextBaseUrl: String = "https://next.bgm.tv/p1",
    private val limits: BangumiCommentResponseLimits = BangumiCommentResponseLimits(),
    private val gatewayEndpoint: BangumiGatewayEndpoint? = null,
    private val fallbackOfficialApiUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
    private val fallbackOfficialNextUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
    private val requestTimeoutMs: Long = DEFAULT_JSON_API_TIMEOUT_MS,
    private val allowNextEpisodesFallback: Boolean = false,
) : BangumiCommentTransport {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private fun canInlineOfficialFallback(circuitOpen: Boolean): Boolean {
        if (BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) return false
        return circuitOpen || !BangumiGatewayRequestGate.isOfficialBridgeOnCooldown()
    }

    private suspend fun <T> runOfficialFallback(
        officialCall: suspend () -> T,
        markGatewayDegradedOnSuccess: Boolean,
    ): T = try {
        val result = officialCall()
        BangumiGatewayRequestGate.recordOfficialFallbackSuccess()
        if (markGatewayDegradedOnSuccess) {
            BangumiGatewayRequestGate.recordGatewayConfirmedDegradedByOfficialSuccess()
        }
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        if (err !is BangumiCommentApiException || err.statusCode == 429 || err.statusCode >= 500) {
            BangumiGatewayRequestGate.recordOfficialFallbackFailure()
        }
        throw err
    }

    override suspend fun getEpisodes(subjectId: Long, limit: Int, offset: Int): BangumiEpisodesDto {
        require(subjectId > 0)
        val gw = gatewayEndpoint
        if (gw != null) {
            val permit = BangumiGatewayRequestGate.acquireGatewayRoutePermit()
            if (permit == GatewayRoutePermit.OPEN_SKIP) {
                if (BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    throw BangumiBothPathsUnavailableException()
                }
                return runOfficialFallback(
                    officialCall = {
                        fetchEpisodesOfficialWithNextFallback(
                            v0Base = fallbackOfficialApiUrl,
                            nextBase = fallbackOfficialNextUrl,
                            subjectId = subjectId,
                            limit = limit,
                            offset = offset,
                        )
                    },
                    markGatewayDegradedOnSuccess = false,
                )
            }
            val wasHalfOpen = permit == GatewayRoutePermit.HALF_OPEN_PROBE
            val body = try {
                gw.episodes(
                    subjectId = subjectId,
                    limit = limit.coerceIn(1, GATEWAY_MAX_EPISODE_PAGE_SIZE),
                    offset = offset.coerceAtLeast(0),
                    maxBytes = limits.episodeIndexBytes,
                    type = -1,
                    wasHalfOpenProbe = wasHalfOpen,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: BangumiGatewayHttpException) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if ((e.statusCode >= 500 || (e.statusCode == 429 && circuitOpen)) && canInlineOfficialFallback(circuitOpen)) {
                    return runOfficialFallback(
                        officialCall = {
                            fetchEpisodesOfficialWithNextFallback(
                                v0Base = fallbackOfficialApiUrl,
                                nextBase = fallbackOfficialNextUrl,
                                subjectId = subjectId,
                                limit = limit,
                                offset = offset,
                            )
                        },
                        markGatewayDegradedOnSuccess = true,
                    )
                }
                val msg = if (e.statusCode == 429 && e.retryAfterSeconds != null) {
                    "Bangumi HTTP 429 (${e.retryAfterSeconds}s)"
                } else {
                    e.message ?: "Bangumi HTTP ${e.statusCode}"
                }
                throw BangumiCommentApiException(e.statusCode, msg)
            } catch (e: BangumiRateLimitException) {
                if (BangumiGatewayRequestGate.isGatewayCircuitOpen() && !BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    return runOfficialFallback(
                        officialCall = {
                            fetchEpisodesOfficialWithNextFallback(
                                v0Base = fallbackOfficialApiUrl,
                                nextBase = fallbackOfficialNextUrl,
                                subjectId = subjectId,
                                limit = limit,
                                offset = offset,
                            )
                        },
                        markGatewayDegradedOnSuccess = false,
                    )
                }
                throw BangumiCommentApiException(429, e.message ?: "Bangumi HTTP 429")
            } catch (e: BangumiApiException) {
                throw e
            } catch (e: kotlinx.serialization.SerializationException) {
                throw e
            } catch (err: Throwable) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if (canInlineOfficialFallback(circuitOpen)) {
                    return runOfficialFallback(
                        officialCall = {
                            fetchEpisodesOfficialWithNextFallback(
                                v0Base = fallbackOfficialApiUrl,
                                nextBase = fallbackOfficialNextUrl,
                                subjectId = subjectId,
                                limit = limit,
                                offset = offset,
                            )
                        },
                        markGatewayDegradedOnSuccess = true,
                    )
                }
                if (circuitOpen && BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    throw BangumiBothPathsUnavailableException()
                }
                throw err
            }
            return json.decodeFromString(BangumiEpisodesDto.serializer(), body)
        }
        return fetchEpisodesOfficialWithNextFallback(
            v0Base = officialBaseUrl,
            nextBase = nextBaseUrl,
            subjectId = subjectId,
            limit = limit,
            offset = offset,
        )
    }

    private suspend fun fetchEpisodesOfficialWithNextFallback(
        v0Base: String,
        nextBase: String,
        subjectId: Long,
        limit: Int,
        offset: Int,
    ): BangumiEpisodesDto {
        if (!allowNextEpisodesFallback) {
            return fetchEpisodesDirect(v0Base, subjectId, limit, offset)
        }
        if (BangumiGatewayRequestGate.isOfficialV0OnCooldown()) {
            return fetchEpisodesNext(nextBase, subjectId, limit, offset)
        }
        return try {
            val res = fetchEpisodesDirect(
                base = v0Base,
                subjectId = subjectId,
                limit = limit,
                offset = offset,
                timeoutOverrideMs = minOf(requestTimeoutMs, OFFICIAL_V0_PRIMARY_TIMEOUT_MS),
            )
            BangumiGatewayRequestGate.recordOfficialV0Success()
            res
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: kotlinx.serialization.SerializationException) {
            throw e
        } catch (err: Throwable) {
            if (err is BangumiCommentApiException && err.statusCode in 400..499 && err.statusCode != 429) {
                throw err
            }
            BangumiGatewayRequestGate.recordOfficialV0Failure()
            fetchEpisodesNext(nextBase, subjectId, limit, offset)
        }
    }

    private suspend fun fetchEpisodesDirect(
        base: String,
        subjectId: Long,
        limit: Int,
        offset: Int,
        timeoutOverrideMs: Long = requestTimeoutMs,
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
            timeoutOverrideMs = timeoutOverrideMs,
        )
        return json.decodeFromString(BangumiEpisodesDto.serializer(), body)
    }

    private suspend fun fetchEpisodesNext(
        base: String,
        subjectId: Long,
        limit: Int,
        offset: Int,
    ): BangumiEpisodesDto {
        val lim = limit.coerceIn(1, NEXT_MAX_EPISODE_PAGE_SIZE)
        val safeOffset = offset.coerceAtLeast(0)
        val body = execute(
            baseUrl = base,
            path = "/subjects/$subjectId/episodes",
            parameters = mapOf(
                "limit" to lim.toString(),
                "offset" to safeOffset.toString(),
            ),
            maxBytes = limits.episodeIndexBytes,
        )
        val next = json.decodeFromString(BangumiNextEpisodesDto.serializer(), body)
        return BangumiEpisodesDto(
            data = next.data.map { ep ->
                BangumiEpisodeDto(
                    id = ep.id,
                    subject_id = ep.subjectID.takeIf { it > 0L } ?: ep.subject_id.takeIf { it > 0L } ?: subjectId,
                    type = ep.type,
                    ep = ep.ep,
                    sort = ep.sort,
                    name = ep.name,
                    name_cn = ep.nameCN.ifBlank { ep.name_cn },
                    comment = ep.comment,
                )
            },
            total = next.total.coerceAtLeast(next.data.size),
            limit = lim,
            offset = safeOffset,
        )
    }

    override suspend fun getEpisodeComments(episodeId: Long): List<BangumiEpisodeCommentDto> =
        getEpisodeCommentsWithSource(episodeId).comments

    override suspend fun getEpisodeCommentsWithSource(episodeId: Long): BangumiEpisodeCommentsPayload {
        require(episodeId > 0)
        val gw = gatewayEndpoint
        if (gw != null) {
            val permit = BangumiGatewayRequestGate.acquireGatewayRoutePermit()
            if (permit == GatewayRoutePermit.OPEN_SKIP) {
                if (BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    throw BangumiBothPathsUnavailableException()
                }
                return BangumiEpisodeCommentsPayload(
                    comments = runOfficialFallback(
                        officialCall = { fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId) },
                        markGatewayDegradedOnSuccess = false,
                    ),
                    usedOfficialFallback = true,
                )
            }
            val wasHalfOpen = permit == GatewayRoutePermit.HALF_OPEN_PROBE
            val body = try {
                gw.episodeComments(episodeId, maxBytes = limits.episodeCommentsBytes, wasHalfOpenProbe = wasHalfOpen)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: BangumiGatewayHttpException) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if ((e.statusCode >= 500 || (e.statusCode == 429 && circuitOpen)) && canInlineOfficialFallback(circuitOpen)) {
                    return BangumiEpisodeCommentsPayload(
                        comments = runOfficialFallback(
                            officialCall = { fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId) },
                            markGatewayDegradedOnSuccess = true,
                        ),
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
                if (BangumiGatewayRequestGate.isGatewayCircuitOpen() && !BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    return BangumiEpisodeCommentsPayload(
                        comments = runOfficialFallback(
                            officialCall = { fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId) },
                            markGatewayDegradedOnSuccess = false,
                        ),
                        usedOfficialFallback = true,
                    )
                }
                throw BangumiCommentApiException(429, e.message ?: "Bangumi HTTP 429")
            } catch (e: BangumiApiException) {
                throw e
            } catch (e: kotlinx.serialization.SerializationException) {
                throw e
            } catch (err: Throwable) {
                val circuitOpen = BangumiGatewayRequestGate.isGatewayCircuitOpen()
                if (canInlineOfficialFallback(circuitOpen)) {
                    return BangumiEpisodeCommentsPayload(
                        comments = runOfficialFallback(
                            officialCall = { fetchEpisodeCommentsDirect(fallbackOfficialNextUrl, episodeId) },
                            markGatewayDegradedOnSuccess = true,
                        ),
                        usedOfficialFallback = true,
                    )
                }
                if (circuitOpen && BangumiGatewayRequestGate.isOfficialFallbackOnCooldown()) {
                    throw BangumiBothPathsUnavailableException()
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
        timeoutOverrideMs: Long = requestTimeoutMs,
    ): String = withTimeoutOrNull(timeoutOverrideMs) {
        httpClient.prepareGet(baseUrl.trimEnd('/') + path) {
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
                throw BangumiCommentApiException(response.status.value, "Bangumi returned non-JSON content")
            }
            readLimitedJson(response.bodyAsChannel(), maxBytes)
        }
    } ?: throw BangumiRequestTimeoutException(timeoutOverrideMs)

    private companion object {
        const val USER_AGENT = UVU_PLUGIN_USER_AGENT
        const val MAX_EPISODE_PAGE_SIZE = 200
        const val GATEWAY_MAX_EPISODE_PAGE_SIZE = 100
        const val NEXT_MAX_EPISODE_PAGE_SIZE = 100
        const val DEFAULT_JSON_API_TIMEOUT_MS = 12_000L
        const val OFFICIAL_V0_PRIMARY_TIMEOUT_MS = 5_000L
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
private data class BangumiNextEpisodesDto(
    val data: List<BangumiNextEpisodeDto> = emptyList(),
    val total: Int = 0,
)

@Serializable
private data class BangumiNextEpisodeDto(
    val id: Long,
    val subjectID: Long = 0L,
    val subject_id: Long = 0L,
    val type: Int = 0,
    val ep: Double? = null,
    val sort: Double = Double.NaN,
    val name: String = "",
    val nameCN: String = "",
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
