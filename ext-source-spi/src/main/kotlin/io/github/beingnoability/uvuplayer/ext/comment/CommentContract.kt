package io.github.beingnoability.uvuplayer.ext.comment

import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsValidationError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public enum class CommentGranularity {
    EPISODE,
    SUBJECT_ONLY,
    BOTH,
}

public enum class CommentSortOrder {
    DEFAULT,
    HOT,
    LATEST,
    TOP_RATED,
}

public enum class CommentPaginationMode {
    ALL_AT_ONCE,
    CURSOR_PAGED,
}

public enum class CommentReplyMode {
    NONE,
    INLINE,
    /** Reserved for v2 lazy-loaded nested reply threads (`CommentThread.hasMoreReplies` + `CommentSource.fetchReplies`); current UI renders inline replies only. */
    LAZY_LOAD,
}

public sealed interface CommentTarget {
    public data class Subject(val subjectId: String) : CommentTarget
    public data class Episode(val subjectId: String, val episodeId: String) : CommentTarget
}

public data class CommentSourceCapabilities(
    val granularity: CommentGranularity = CommentGranularity.EPISODE,
    val paginationMode: CommentPaginationMode = CommentPaginationMode.ALL_AT_ONCE,
    val replyMode: CommentReplyMode = CommentReplyMode.INLINE,
    val supportedSorts: Set<CommentSortOrder> = setOf(
        CommentSortOrder.DEFAULT,
        CommentSortOrder.HOT,
        CommentSortOrder.LATEST,
    ),
    val serverSideSort: Boolean = false,
    val supportsDirectSubjectIdSearch: Boolean = false,
    val externalIdNamespaces: Set<String> = emptySet(),
)

public data class CommentRichText(val nodes: List<CommentRichTextNode>) {
    public val hasSpoiler: Boolean get() = nodes.any(CommentRichTextNode::containsSpoiler)
}

public sealed interface CommentRichTextNode {
    public data class Text(val value: String) : CommentRichTextNode
    public data class Styled(
        val style: CommentTextStyle,
        val children: List<CommentRichTextNode>,
        val value: String? = null,
    ) : CommentRichTextNode

    public data class Link(val url: String, val children: List<CommentRichTextNode>) : CommentRichTextNode
    public data class ImagePlaceholder(val url: String?) : CommentRichTextNode
    public data class Emoji(
        val code: String,
        val imageUrl: String? = null,
        val unicode: String? = null,
    ) : CommentRichTextNode
}

public enum class CommentTextStyle { BOLD, ITALIC, UNDERLINE, STRIKE, QUOTE, SPOILER, COLOR, SIZE }

private fun CommentRichTextNode.containsSpoiler(): Boolean = when (this) {
    is CommentRichTextNode.Styled -> style == CommentTextStyle.SPOILER || children.any(CommentRichTextNode::containsSpoiler)
    is CommentRichTextNode.Link -> children.any(CommentRichTextNode::containsSpoiler)
    else -> false
}

public data class CommentAuthor(
    val id: String,
    val username: String,
    val nickname: String,
    val signature: String? = null,
    val avatarUrl: String? = null,
) {
    public val displayName: String get() = nickname.ifBlank { username }
}

public data class CommentReply(
    val id: String,
    val author: CommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val relatedCommentId: String = "",
    val replyToAuthorName: String? = null,
)

public data class CommentThread(
    val id: String,
    val author: CommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val replies: List<CommentReply>,
    val reactionCount: Int,
    val replyCount: Int = replies.size,
    val hasMoreReplies: Boolean = false,
)

public data class CommentPage(
    val threads: List<CommentThread>,
    val nextCursor: String? = null,
    val totalCount: Int? = null,
)

public data class CommentReplyPage(
    val replies: List<CommentReply>,
    val nextCursor: String? = null,
)

public data class CommentEpisodeRef(
    val id: String,
    val isSpecial: Boolean,
    val sort: Double,
    val episodeNumber: Double?,
    val title: String,
    val commentCount: Int,
)

public sealed interface CommentEpisodeMapping {
    public data class Mapped(val episode: CommentEpisodeRef) : CommentEpisodeMapping
    public data object InvalidLocalEpisode : CommentEpisodeMapping
    public data object NotFound : CommentEpisodeMapping
    public data object Conflict : CommentEpisodeMapping
}

public enum class CommentAttributionOrigin {
    MANUAL_OVERRIDE,
    MANUAL_EMPTY,
    EXTERNAL_METADATA,
    LOCAL_CACHE,
    CROSS_SOURCE_HINT,
    CATALOG_SEARCH,
    NONE,
}

public data class CommentSubjectCandidate(
    val subjectId: String,
    val title: String,
    val originalTitle: String? = null,
    val date: String? = null,
    val episodeCount: Int? = null,
)

public data class CommentAttributionContext(
    val mediaCacheKey: String?,
    val fileName: String,
    val signals: MediaIdentitySignals,
    val episodeHint: Int? = null,
    val seasonHint: Int? = null,
    val episodeOffsetHint: Long = 0L,
    val externalIds: Map<String, String> = emptyMap(),
    val externalHints: Map<String, String> = emptyMap(),
    val manualSubjectId: String? = null,
    val folderCacheKey: String? = null,
)

public data class CommentAttributionResult(
    val sourceId: String,
    val subjectId: String?,
    val episodeId: String?,
    val episodeSort: Double?,
    val episodeTitle: String?,
    val subjectTitle: String?,
    val origin: CommentAttributionOrigin,
    val conflict: Boolean = false,
    val confidence: MatchConfidence = if (conflict || subjectId.isNullOrBlank()) MatchConfidence.LOW else MatchConfidence.HIGH,
    val candidates: List<CommentSubjectCandidate> = emptyList(),
    val publishedHints: Map<String, String> = emptyMap(),
) {
    public val isExplicitlyEmpty: Boolean
        get() = origin == CommentAttributionOrigin.MANUAL_EMPTY

    public val isLowConfidence: Boolean
        get() = !isExplicitlyEmpty && confidence == MatchConfidence.LOW
}

public enum class CommentImageUrlDecision {
    AUTO_LOAD,
    CLICK_TO_LOAD,
    REJECT,
}

/**
 * 源级图片安全与鉴权策略契约：
 * 所有真实图片下载、SSRF 防护、流式读取、磁盘缓存与导出均由 `:ext-comment` 的通用管道统一托管，
 * 源只需声明白名单策略与可选请求头（如防盗链 Referer / UA）。
 */
public interface CommentMediaPolicy {
    public val policyVersion: Int get() = 1
    public fun evaluateImageUrl(url: String): CommentImageUrlDecision = CommentImageUrlDecision.CLICK_TO_LOAD
    public fun requestHeaders(url: String): Map<String, String> = emptyMap()
    public fun insecureImageOrigins(): Set<String> = emptySet()
    public fun proxyOverride(): String? = null
}

public object DefaultCommentMediaPolicy : CommentMediaPolicy

/**
 * 通用集号映射：
 * 优先按 `episodeNumber` 精确匹配；当条目未提供 `episodeNumber`（为 `null`）时，严格按 KDoc 约定回退至 `sort`。
 */
public fun mapCommentEpisode(
    localEpisodeNumber: Long,
    remoteEpisodes: List<CommentEpisodeRef>,
    episodeOffset: Long = 0L,
): CommentEpisodeMapping {
    if (localEpisodeNumber <= 0L) return CommentEpisodeMapping.InvalidLocalEpisode
    val regular = remoteEpisodes.filter { it.id.isNotBlank() && !it.isSpecial }
    fun Double?.exactLong(): Long? =
        this?.takeIf { it.isFinite() && it > 0.0 && it < Long.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toLong()

    fun matchesByEp(coordinate: Long): List<CommentEpisodeRef> {
        val byEp = regular.filter { it.episodeNumber.exactLong() == coordinate }
        if (byEp.isNotEmpty()) return byEp
        return regular.filter { it.episodeNumber == null && it.sort.exactLong() == coordinate }
    }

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
 * 第三方评论源纯 JVM 契约：
 * 支持分集评论（`EPISODE`）、整部/电影级评论（`SUBJECT_ONLY`）或双粒度（`BOTH`），
 * 以及一次性全量或游标分页（`CURSOR_PAGED`）。
 */
public interface CommentSource {
    public val sourceId: String
    public val displayName: LocalizedText
    public val defaultPriority: Int get() = 100
    public val capabilities: CommentSourceCapabilities
    public val settingsSchema: SourceSettingsSchema get() = SourceSettingsSchema()
    public val supportsConnectionTest: Boolean get() = false
    public val mediaPolicyFlow: StateFlow<CommentMediaPolicy>
        get() = DEFAULT_MEDIA_POLICY_FLOW

    public suspend fun onSettingsChanged(values: Map<String, String>, secrets: Map<String, String>) {}

    public fun validateSettings(values: Map<String, String>, secrets: Map<String, String>): List<SourceSettingsValidationError> =
        emptyList()

    public suspend fun testConnection(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): SourceConnectionTestResult? = null

    public suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult

    public suspend fun searchSubjects(keyword: String, limit: Int = 20): List<CommentSubjectCandidate>

    public suspend fun resolveEpisodes(subjectId: String, refresh: Boolean = false): List<CommentEpisodeRef> = emptyList()

    public suspend fun fetchComments(
        target: CommentTarget,
        sort: CommentSortOrder = CommentSortOrder.DEFAULT,
        cursor: String? = null,
        refresh: Boolean = false,
    ): CommentPage

    /** Reserved for v2 `CommentReplyMode.LAZY_LOAD` nested reply pagination; not yet invoked by the v1 comment panel UI. */
    public suspend fun fetchReplies(
        threadId: String,
        cursor: String? = null,
    ): CommentReplyPage = CommentReplyPage(emptyList())

    public fun mapLocalEpisode(
        localEpisodeNumber: Long,
        remoteEpisodes: List<CommentEpisodeRef>,
        episodeOffset: Long = 0L,
    ): CommentEpisodeMapping = mapCommentEpisode(localEpisodeNumber, remoteEpisodes, episodeOffset)

    public suspend fun clearMemoryCache() {}

    /** 用户主动触发重试/刷新或切换网络时，通知源清除本地瞬时熔断/冷却状态以便立即重新探测。 */
    public suspend fun resetTransientHealth() {}

    public fun close() {}

    private companion object {
        val DEFAULT_MEDIA_POLICY_FLOW: StateFlow<CommentMediaPolicy> =
            MutableStateFlow<CommentMediaPolicy>(DefaultCommentMediaPolicy).asStateFlow()
    }
}

/** `META-INF/services/io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory` 服务发现工厂。 */
public interface CommentSourceFactory {
    public val sourceId: String
    public val displayName: LocalizedText
    public val defaultPriority: Int get() = 100
    public val defaultEnabled: Boolean get() = true
    public fun create(context: SourceRuntimeContext): CommentSource
}
