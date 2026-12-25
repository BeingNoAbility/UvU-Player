package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.runtime.ExpiringMemoryCache
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

interface BangumiCommentProviderContract {
    suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean = false): List<BangumiEpisodeRef>
    suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean = false): List<BangumiEpisodeCommentThread>
    suspend fun clear()
    /** 响应式标记：最近一次评论加载是否由 GATEWAY 回落至 OFFICIAL（供 UI 同步放行 official 表情/图片主机）。 */
    val usedOfficialFallbackFlow: StateFlow<Boolean> get() = NO_FALLBACK_FLOW

    private companion object {
        val NO_FALLBACK_FLOW: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    }
}

class BangumiCommentProvider(
    private val api: BangumiCommentTransport,
    private val isEnabled: () -> Boolean = { true },
    private val allowedAvatarHosts: Set<String> = setOf("lain.bgm.tv"),
    private val imageBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
    cacheTtlMillis: Long = ExpiringMemoryCache.DEFAULT_TTL_MILLIS,
    cacheMaxEntries: Int = ExpiringMemoryCache.DEFAULT_MAX_ENTRIES,
    nowMillis: () -> Long = ::currentTimeMillis,
) : BangumiCommentProviderContract {
    private val episodeIndexCacheEntries = (cacheMaxEntries / 3).coerceAtLeast(1)
    private val episodeCommentCacheEntries = (cacheMaxEntries - episodeIndexCacheEntries).coerceAtLeast(1)
    private val episodeIndexCache = ExpiringMemoryCache<Long, List<BangumiEpisodeRef>>(
        cacheTtlMillis,
        episodeIndexCacheEntries,
        nowMillis,
    )
    private val episodeCommentsCache = ExpiringMemoryCache<Long, List<BangumiEpisodeCommentThread>>(
        cacheTtlMillis,
        episodeCommentCacheEntries,
        nowMillis,
    )

    private val mutableUsedOfficialFallback = MutableStateFlow(false)
    override val usedOfficialFallbackFlow: StateFlow<Boolean> = mutableUsedOfficialFallback.asStateFlow()

    init {
        require(cacheMaxEntries >= 2)
    }

    override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean): List<BangumiEpisodeRef> {
        ensureEnabled()
        return episodeIndexCache.getOrLoad(subjectId, refresh) {
            ensureEnabled()
            withContext(Dispatchers.Default) {
                val result = mutableListOf<BangumiEpisodeRef>()
                var offset = 0
                var total = Int.MAX_VALUE
                var pages = 0
                while (offset < total && pages++ < MAX_EPISODE_PAGES) {
                    val page = api.getEpisodes(subjectId, MAX_EPISODE_PAGE_SIZE, offset)
                    if (page.data.size > MAX_EPISODE_PAGE_SIZE) {
                        throw BangumiCommentContractException("Bangumi episode index page size exceeded limit")
                    }
                    if (page.data.any { it.subject_id != subjectId }) {
                        throw BangumiCommentContractException("Bangumi episode index subject ID mismatch")
                    }
                    total = page.total.coerceAtLeast(0)
                    val mapped = page.data.mapNotNull { dto -> dto.takeIf { it.id > 0 }?.toRef() }
                    result += mapped
                    if (page.data.isEmpty() || offset + page.data.size >= total) break
                    offset += page.data.size
                }
                result.distinctBy { it.id }
            }
        }
    }

    override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean): List<BangumiEpisodeCommentThread> {
        ensureEnabled()
        return episodeCommentsCache.getOrLoad(episodeId, refresh) {
            ensureEnabled()
            withContext(Dispatchers.Default) {
                val payload = api.getEpisodeCommentsWithSource(episodeId)
                val response = payload.comments
                if (response.any { thread ->
                        thread.mainID != episodeId || thread.replies.any { it.mainID != episodeId }
                    }
                ) {
                    throw BangumiCommentContractException("Bangumi episode comment or reply mainID mismatch")
                }
                val usedOfficialFallback = payload.usedOfficialFallback
                mutableUsedOfficialFallback.value = usedOfficialFallback
                val effectiveAvatarHosts = if (usedOfficialFallback) {
                    allowedAvatarHosts + OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts
                } else {
                    allowedAvatarHosts
                }
                val effectiveImageBaseUrl = if (usedOfficialFallback) {
                    OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl
                } else {
                    imageBaseUrl
                }
                response.mapNotNull { dto ->
                    if (dto.id <= 0) null else {
                        val threadAuthor = mapReplyAuthor(dto.user, dto.creatorID, effectiveAvatarHosts)
                        val replyDtos = dto.replies.filter { it.id > 0 }.distinctBy { it.id }
                        val replyAuthors = replyDtos.associate { reply ->
                            reply.id to mapReplyAuthor(reply.user, reply.creatorID, effectiveAvatarHosts)
                        }
                        val authorsByCommentId = buildMap {
                            put(dto.id, threadAuthor.displayName)
                            replyAuthors.forEach { (commentId, author) -> put(commentId, author.displayName) }
                        }
                        val replies = replyDtos.map { reply ->
                            val author = replyAuthors.getValue(reply.id)
                            BangumiEpisodeCommentReply(
                                id = reply.id,
                                author = author,
                                createdAtSeconds = reply.createdAt,
                                content = BangumiBbCodeParser.parse(reply.content, effectiveImageBaseUrl),
                                relatedCommentId = reply.relatedID,
                                replyToAuthorName = authorsByCommentId[reply.relatedID]
                                    ?.takeIf { reply.relatedID != dto.id },
                            )
                        }
                        BangumiEpisodeCommentThread(
                            id = dto.id,
                            author = threadAuthor,
                            createdAtSeconds = dto.createdAt,
                            content = BangumiBbCodeParser.parse(dto.content, effectiveImageBaseUrl),
                            replies = replies,
                            reactionCount = dto.reactions.sumOf { it.users.size.toLong() }
                                .coerceAtMost(Int.MAX_VALUE.toLong())
                                .toInt(),
                        )
                    }
                }.distinctBy { it.id }
            }
        }
    }

    override suspend fun clear() {
        episodeIndexCache.clear()
        episodeCommentsCache.clear()
    }

    private fun ensureEnabled() {
        if (!isEnabled()) throw BangumiCommentsDisabledException()
    }

    private fun mapReplyAuthor(
        user: BangumiUserDto?,
        creatorId: Long,
        hosts: Set<String> = allowedAvatarHosts,
    ): BangumiCommentAuthor =
        (user ?: BangumiUserDto(id = creatorId)).toAuthor(creatorId, hosts)

    private companion object {
        const val MAX_EPISODE_PAGE_SIZE = 200
        const val MAX_EPISODE_PAGES = 32
    }
}

class BangumiCommentsDisabledException : CancellationException("Bangumi comments are disabled")
class BangumiCommentContractException(message: String) : Exception(message)
