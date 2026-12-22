package io.github.beingnoability.uvuplayer.comment.contract

import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CommentRichText(val nodes: List<CommentRichTextNode>) {
    val hasSpoiler: Boolean get() = nodes.any(CommentRichTextNode::containsSpoiler)
}

sealed interface CommentRichTextNode {
    data class Text(val value: String) : CommentRichTextNode
    data class Styled(
        val style: CommentTextStyle,
        val children: List<CommentRichTextNode>,
        val value: String? = null,
    ) : CommentRichTextNode

    data class Link(val url: String, val children: List<CommentRichTextNode>) : CommentRichTextNode
    data class ImagePlaceholder(val url: String?) : CommentRichTextNode
    data class Emoji(val code: String) : CommentRichTextNode
}

enum class CommentTextStyle { BOLD, ITALIC, UNDERLINE, STRIKE, QUOTE, SPOILER, COLOR, SIZE }

private fun CommentRichTextNode.containsSpoiler(): Boolean = when (this) {
    is CommentRichTextNode.Styled -> style == CommentTextStyle.SPOILER || children.any(CommentRichTextNode::containsSpoiler)
    is CommentRichTextNode.Link -> children.any(CommentRichTextNode::containsSpoiler)
    else -> false
}

data class CommentAuthor(
    val id: String,
    val username: String,
    val nickname: String,
    val signature: String? = null,
    val avatarUrl: String? = null,
) {
    /** 昵称优先，次选用户名；两者均空时由 UI 层展示本地化匿名占位名。 */
    val displayName: String get() = nickname.ifBlank { username }
}

data class CommentReply(
    val id: String,
    val author: CommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val relatedCommentId: String = "",
    val replyToAuthorName: String? = null,
)

data class CommentThread(
    val id: String,
    val author: CommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val replies: List<CommentReply>,
    val reactionCount: Int,
)

data class CommentEpisodeRef(
    val id: String,
    val isSpecial: Boolean,
    val sort: Double,
    val episodeNumber: Double?,
    val title: String,
    val commentCount: Int,
)

sealed interface CommentEpisodeMapping {
    data class Mapped(val episode: CommentEpisodeRef) : CommentEpisodeMapping
    data object InvalidLocalEpisode : CommentEpisodeMapping
    data object NotFound : CommentEpisodeMapping
    data object Conflict : CommentEpisodeMapping
}

enum class CommentAttributionSource {
    MANUAL_OVERRIDE,
    MANUAL_EMPTY,
    EXTERNAL_METADATA,
    LOCAL_CACHE,
    CROSS_SOURCE_HINT,
    CATALOG_SEARCH,
}

data class CommentSubjectCandidate(
    val subjectId: String,
    val title: String,
    val originalTitle: String? = null,
    val date: String? = null,
    val episodeCount: Int? = null,
)

data class CommentAttributionRequest(
    val cacheKey: String?,
    val fileName: String,
    val episodeHint: Int? = null,
    val seasonHint: Int? = null,
    val externalIds: Map<String, String> = emptyMap(),
    val externalHints: Map<String, String> = emptyMap(),
    val manualSubjectId: String? = null,
    val signals: MediaIdentitySignals? = null,
    val folderCacheKey: String? = null,
)

data class CommentAttributionResult(
    val providerId: String,
    val subjectId: String?,
    val episodeId: String?,
    val episodeSort: Double?,
    val episodeTitle: String?,
    val subjectTitle: String?,
    val source: CommentAttributionSource,
    val conflict: Boolean,
    val candidates: List<CommentSubjectCandidate>,
    /** 供首播自动匹配阶段向其他域传递的只读线索（例如 `bangumi_subject_id` / `series_title`）。 */
    val crossSourceHints: Map<String, String> = emptyMap(),
) {
    val isExplicitlyEmpty: Boolean
        get() = source == CommentAttributionSource.MANUAL_EMPTY
}

enum class CommentImageUrlDecision {
    AUTO_LOAD,
    CLICK_TO_LOAD,
    REJECT,
}

data class CommentImageRenderConfig(
    val emojiBaseUrl: String = "",
    val allowedImageHosts: Set<String> = emptySet(),
    val allowCustomImageTls: Boolean = false,
    val resolveEmojiPath: (code: String) -> String? = { null },
)

/** 平台无关评论图片加载器（隔离各平台防盗链、Host 白名单与自签 TLS 策略）。 */
interface CommentImageLoader {
    suspend fun loadAvatar(url: String, allowCustomTls: Boolean = false): ByteArray?
    suspend fun loadContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean = false,
    ): ByteArray

    suspend fun shouldRestoreContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean = false,
    ): Boolean = false

    suspend fun invalidateContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean = false,
    ) {}

    fun evaluateContentImagePolicy(
        url: String,
        allowedHosts: Set<String>,
    ): CommentImageUrlDecision = CommentImageUrlDecision.CLICK_TO_LOAD
}

/** 通用集号映射：默认按正片集号精确匹配，再按累计 `sort` 兜底；具体后端亦可覆写自定义映射规则。 */
fun mapCommentEpisode(
    localEpisodeNumber: Long,
    remoteEpisodes: List<CommentEpisodeRef>,
    episodeOffset: Long = 0L,
): CommentEpisodeMapping {
    if (localEpisodeNumber <= 0L) return CommentEpisodeMapping.InvalidLocalEpisode
    val regular = remoteEpisodes.filter { it.id.isNotBlank() && !it.isSpecial }
    fun Double?.exactLong(): Long? =
        this?.takeIf { it.isFinite() && it > 0.0 && it < Long.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toLong()

    fun matchesByEp(coordinate: Long): List<CommentEpisodeRef> =
        regular.filter { it.episodeNumber.exactLong() == coordinate }

    var matches = if (episodeOffset < 0L) {
        val shifted = localEpisodeNumber + episodeOffset
        if (shifted > 0L) matchesByEp(shifted) else emptyList()
    } else {
        emptyList()
    }
    if (matches.isEmpty()) {
        matches = matchesByEp(localEpisodeNumber)
    }
    return when (matches.size) {
        0 -> CommentEpisodeMapping.NotFound
        1 -> CommentEpisodeMapping.Mapped(matches.single())
        else -> CommentEpisodeMapping.Conflict
    }
}

/**
 * 平台无关评论后端契约：
 * 任意第三方评论源（Bangumi / 豆瓣 / AniList / TMDB / Reddit 等）只需实现本接口，
 * 即可直接复用竖屏折叠评论区、横屏/TV 侧边抽屉、选集纠偏、排序、富文本与显式置空机制。
 */
interface CommentSourceBackend {
    val providerId: String
    val displayName: String
    val supportsDirectSubjectIdSearch: Boolean get() = false
    val imageRenderConfigFlow: StateFlow<CommentImageRenderConfig>
        get() = DEFAULT_IMAGE_CONFIG_FLOW

    suspend fun resolveAttribution(request: CommentAttributionRequest): CommentAttributionResult

    suspend fun searchSubjects(keyword: String, limit: Int = 20): List<CommentSubjectCandidate>

    suspend fun resolveEpisodes(subjectId: String, refresh: Boolean = false): List<CommentEpisodeRef>

    suspend fun getEpisodeComments(episodeId: String, refresh: Boolean = false): List<CommentThread>

    fun mapLocalEpisode(
        localEpisodeNumber: Long,
        remoteEpisodes: List<CommentEpisodeRef>,
        episodeOffset: Long = 0L,
    ): CommentEpisodeMapping = mapCommentEpisode(localEpisodeNumber, remoteEpisodes, episodeOffset)

    suspend fun saveManualEpisodeSelection(
        cacheKey: String,
        subjectId: String,
        subjectTitle: String,
        episode: CommentEpisodeRef,
    )

    suspend fun saveExplicitEmpty(
        cacheKey: String,
        folderCacheKey: String?,
    )

    suspend fun clearManualOverride(cacheKey: String)

    suspend fun clearMemoryCache()

    private companion object {
        val DEFAULT_IMAGE_CONFIG_FLOW: StateFlow<CommentImageRenderConfig> =
            MutableStateFlow(CommentImageRenderConfig()).asStateFlow()
    }
}
