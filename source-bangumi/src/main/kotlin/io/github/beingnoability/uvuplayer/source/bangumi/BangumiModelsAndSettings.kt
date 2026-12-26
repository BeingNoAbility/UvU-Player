package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint
import io.github.beingnoability.uvuplayer.ext.runtime.isLoopbackHostLiteral
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.ktor.http.URLProtocol
import io.ktor.http.Url

/** 将通用顶级媒体库分类映射为 Bangumi 服务端 `filter.type`（2=动画，6=三次元）。 */
fun MediaCategoryHint.primaryBangumiTypes(): List<Int> = when (this) {
    MediaCategoryHint.ANIME -> listOf(2)
    MediaCategoryHint.REAL -> listOf(6)
    MediaCategoryHint.MOVIE -> listOf(2, 6)
    MediaCategoryHint.AUTO -> listOf(2)
}

enum class BangumiCandidateSource {
    EXT_LINKER,
    TITLE_SEARCH,
    ID_LOOKUP,
    SEQUEL_GRAPH,
}

data class BangumiCandidate(
    val subjectId: Long,
    val title: String,
    val originalTitle: String? = null,
    val date: String? = null,
    val type: Int? = null,
    val episodeCount: Int? = null,
    val sources: Set<BangumiCandidateSource>,
    val evidence: String? = null,
    val seasonExact: Boolean = false,
    val platform: String? = null,
    val ratingTotal: Int? = null,
)

data class BangumiRelatedSubject(
    val id: Long,
    val type: Int,
    val name: String = "",
    val nameCn: String = "",
    val relation: String = "",
    val date: String? = null,
) {
    val displayTitle: String get() = nameCn.ifBlank { name }
}

enum class BangumiSourcePreset {
    GATEWAY,
    OFFICIAL,
    CUSTOM_GATEWAY,
    CUSTOM,
}

data class BangumiEndpointConfig(
    val preset: BangumiSourcePreset,
    val apiBaseUrl: String,
    val nextApiBaseUrl: String,
    val imageBaseUrl: String,
) {
    val identity: String
        get() = listOf(preset.name, apiBaseUrl, nextApiBaseUrl, imageBaseUrl).joinToString("|")

    /** 始终保留官方 `lain.bgm.tv` 以免开启网关图床但未开启响应重写时丢失头像；开启自建图床时同步放行图床主机。 */
    val allowedAvatarHosts: Set<String>
        get() = buildSet {
            add(OFFICIAL_LAIN_HOST)
            parseGatewayOrHttpsBaseUrl(imageBaseUrl, allowLoopbackHttp = true).normalizedUrl
                ?.let { Url(it).host.lowercase() }
                ?.takeIf { it.isNotBlank() }
                ?.let(::add)
        }
}

data class BangumiBaseUrlValidation(
    val normalizedUrl: String? = null,
    val errorMessage: LocalizedText? = null,
) {
    val isValid: Boolean get() = normalizedUrl != null
}

/**
 * 规范化 Bangumi cfdanban 网关地址：
 * 仅剥离尾随 `/` 及误粘 `/v0`、`/p1` 后缀，绝不盲拼 `/bgm`，
 * 同时兼容单域名路径前缀（`https://api.example.com/bgm`）与独立子域名（`https://bgm.example.com`）。
 */
internal fun normalizeBangumiGatewayBaseUrl(raw: String): String {
    var s = raw.trim().trimEnd('/')
    val lower = s.lowercase()
    when {
        lower.endsWith("/v0") -> s = s.dropLast("/v0".length).trimEnd('/')
        lower.endsWith("/p1") -> s = s.dropLast("/p1".length).trimEnd('/')
    }
    return s
}

internal fun deriveDefaultGatewayImageBaseUrl(normalizedGatewayBase: String): String {
    if (normalizedGatewayBase.isEmpty()) return OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl
    val path = runCatching { Url(normalizedGatewayBase).encodedPath.trimEnd('/') }.getOrDefault("")
    return if (path.isEmpty()) "$normalizedGatewayBase/bgm/lain" else "$normalizedGatewayBase/lain"
}

internal fun resolveBangumiGatewayEndpoints(
    preset: BangumiSourcePreset,
    gatewayBaseUrl: String,
    proxyImages: Boolean = false,
    customImageBaseUrl: String = "",
): BangumiEndpointConfig {
    val base = normalizeBangumiGatewayBaseUrl(gatewayBaseUrl)
    val effectiveImageUrl = if (proxyImages) {
        parseBangumiGatewayUrl(customImageBaseUrl).normalizedUrl
            ?: deriveDefaultGatewayImageBaseUrl(base)
    } else {
        OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl
    }
    return BangumiEndpointConfig(
        preset = preset,
        apiBaseUrl = base,
        nextApiBaseUrl = if (base.isNotEmpty()) "$base/p1" else "",
        imageBaseUrl = effectiveImageUrl,
    )
}

fun resolveBangumiMirrorEndpoints(
    customApiBaseUrl: String,
    customNextApiBaseUrl: String,
    customImageBaseUrl: String,
): BangumiEndpointConfig = BangumiEndpointConfig(
    preset = BangumiSourcePreset.CUSTOM,
    apiBaseUrl = parseHttpsBaseUrl(customApiBaseUrl).normalizedUrl ?: OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
    nextApiBaseUrl = parseHttpsBaseUrl(customNextApiBaseUrl).normalizedUrl ?: OFFICIAL_BANGUMI_ENDPOINTS.nextApiBaseUrl,
    imageBaseUrl = parseHttpsBaseUrl(customImageBaseUrl).normalizedUrl ?: OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
)

fun parseHttpsBaseUrl(value: String): BangumiBaseUrlValidation =
    parseGatewayOrHttpsBaseUrl(value, allowLoopbackHttp = false)

fun parseBangumiGatewayUrl(value: String): BangumiBaseUrlValidation =
    parseGatewayOrHttpsBaseUrl(value, allowLoopbackHttp = true)

private fun parseGatewayOrHttpsBaseUrl(
    value: String,
    allowLoopbackHttp: Boolean,
): BangumiBaseUrlValidation {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) {
        return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(en = "must not be empty", zh = "不能为空"),
        )
    }
    if (trimmed.length > MAX_BANGUMI_BASE_URL_LENGTH) {
        return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(
                en = "length must not exceed $MAX_BANGUMI_BASE_URL_LENGTH characters",
                zh = "长度不能超过 $MAX_BANGUMI_BASE_URL_LENGTH 个字符",
            ),
        )
    }
    val parsed = runCatching { Url(trimmed) }.getOrNull()
        ?: return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(en = "invalid format", zh = "格式无效"),
        )
    val proto = parsed.protocolOrNull
    val isAllowedScheme = proto == URLProtocol.HTTPS ||
        (allowLoopbackHttp && proto == URLProtocol.HTTP && isLoopbackHostLiteral(parsed.host))
    if (!isAllowedScheme) {
        return BangumiBaseUrlValidation(
            errorMessage = if (allowLoopbackHttp) {
                LocalizedText(en = "must use https:// (http:// allowed only for loopback)", zh = "必须使用 https://（仅本机回环允许 http://）")
            } else {
                LocalizedText(en = "must use https://", zh = "必须使用 https://")
            },
        )
    }
    if (parsed.host.isBlank()) {
        return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(en = "missing host", zh = "缺少主机名"),
        )
    }
    if (parsed.user != null || parsed.password != null) {
        return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(en = "must not contain user:password@", zh = "不能包含 user:password@"),
        )
    }
    if (parsed.encodedQuery.isNotEmpty() || parsed.trailingQuery || '#' in trimmed) {
        return BangumiBaseUrlValidation(
            errorMessage = LocalizedText(en = "must not contain query parameters or fragments", zh = "不能包含查询参数或片段"),
        )
    }
    return BangumiBaseUrlValidation(normalizedUrl = trimmed.trimEnd('/'))
}

internal fun isOfficialLainUrl(url: String): Boolean {
    val parsed = runCatching { Url(url.trim()) }.getOrNull() ?: return false
    return parsed.host.equals(OFFICIAL_LAIN_HOST, ignoreCase = true)
}

fun isAllowedBangumiAvatarUrl(value: String?, allowedHosts: Set<String>): Boolean {
    if (value.isNullOrBlank() || value.length > MAX_BANGUMI_AVATAR_URL_LENGTH || allowedHosts.isEmpty()) return false
    val parsed = runCatching { Url(value) }.getOrNull() ?: return false
    val proto = parsed.protocolOrNull
    val schemeOk = proto == URLProtocol.HTTPS ||
        (proto == URLProtocol.HTTP && isLoopbackHostLiteral(parsed.host))
    return schemeOk &&
        parsed.host.lowercase() in allowedHosts &&
        parsed.user == null &&
        parsed.password == null &&
        '#' !in value
}

fun bangumiContentImageUrlPolicy(value: String?, allowedHosts: Set<String>): CommentImageUrlDecision {
    if (value.isNullOrBlank() || value.length > MAX_BANGUMI_CONTENT_IMAGE_URL_LENGTH) return CommentImageUrlDecision.REJECT
    val parsed = runCatching { Url(value) }.getOrNull() ?: return CommentImageUrlDecision.REJECT
    val protocol = parsed.protocolOrNull
    if (protocol != URLProtocol.HTTP && protocol != URLProtocol.HTTPS) return CommentImageUrlDecision.REJECT
    if (parsed.user != null || parsed.password != null) return CommentImageUrlDecision.REJECT
    if ('#' in value) return CommentImageUrlDecision.REJECT
    val trustedLoopback = protocol == URLProtocol.HTTP && isLoopbackHostLiteral(parsed.host)
    return when {
        parsed.host.lowercase() in allowedHosts && (protocol == URLProtocol.HTTPS || trustedLoopback) -> CommentImageUrlDecision.AUTO_LOAD
        else -> CommentImageUrlDecision.CLICK_TO_LOAD
    }
}

val OFFICIAL_BANGUMI_ENDPOINTS = BangumiEndpointConfig(
    preset = BangumiSourcePreset.OFFICIAL,
    apiBaseUrl = "https://api.bgm.tv",
    nextApiBaseUrl = "https://next.bgm.tv/p1",
    imageBaseUrl = "https://lain.bgm.tv",
)

private const val MAX_BANGUMI_BASE_URL_LENGTH = 512
private const val MAX_BANGUMI_AVATAR_URL_LENGTH = 1024
const val MAX_BANGUMI_CONTENT_IMAGE_URL_LENGTH = 2048

data class BangumiCommentAuthor(
    val id: Long,
    val username: String,
    val nickname: String,
    val signature: String? = null,
    val avatarUrl: String? = null,
) {
    val displayName: String get() = nickname.ifBlank { username.ifBlank { "Bangumi User" } }
}

data class BangumiEpisodeCommentReply(
    val id: Long,
    val author: BangumiCommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val relatedCommentId: Long = 0,
    val replyToAuthorName: String? = null,
)

data class BangumiEpisodeCommentThread(
    val id: Long,
    val author: BangumiCommentAuthor,
    val createdAtSeconds: Long,
    val content: CommentRichText,
    val replies: List<BangumiEpisodeCommentReply>,
    val reactionCount: Int,
)

data class BangumiEpisodeRef(
    val id: Long,
    val type: Int,
    val sort: Double,
    val episodeNumber: Double?,
    val title: String,
    val commentCount: Int,
)

sealed interface BangumiEpisodeMapping {
    data class Mapped(val episode: BangumiEpisodeRef) : BangumiEpisodeMapping
    data object InvalidLocalEpisode : BangumiEpisodeMapping
    data object NotFound : BangumiEpisodeMapping
    data object Conflict : BangumiEpisodeMapping
}

private fun Double?.toExactPositiveLong(): Long? =
    this?.takeIf { it.isFinite() && it > 0.0 && it < Long.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toLong()

private fun Double?.matchesExactDouble(target: Double): Boolean =
    this != null && this.isFinite() && kotlin.math.abs(this - target) < 1e-6

data class BangumiEpisodeMapOptions(
    val bangumiOffset: Long = 0L,
    val allowCumulativeSortFallback: Boolean = false,
    val siblingMinEpisode: Int? = null,
    val allowZero: Boolean = false,
    val isSpecial: Boolean = false,
    val specialIndex: Int? = null,
    val episodeDecimalHint: Double? = null,
)

fun mapBangumiEpisode(
    localEpisodeNumber: Long,
    remoteEpisodes: List<BangumiEpisodeRef>,
    options: BangumiEpisodeMapOptions = BangumiEpisodeMapOptions(),
): BangumiEpisodeMapping {
    val bangumiOffset = options.bangumiOffset
    val allowCumulativeSortFallback = options.allowCumulativeSortFallback
    val siblingMinEpisode = options.siblingMinEpisode
    val allowZero = options.allowZero
    val isSpecial = options.isSpecial
    val specialIndex = options.specialIndex
    val episodeDecimalHint = options.episodeDecimalHint
    if (isSpecial) {
        val idx = specialIndex?.takeIf { it > 0 }?.toLong() ?: return BangumiEpisodeMapping.NotFound
        val spEpisodes = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val byEp = spEpisodes.filter { it.episodeNumber.toExactPositiveLong() == idx }
        val matches = byEp.ifEmpty { spEpisodes.filter { it.sort.toExactPositiveLong() == idx } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (episodeDecimalHint != null && episodeDecimalHint.isFinite() && episodeDecimalHint > 0.0) {
        val regular = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }
        val sp = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val matches = regular.filter { it.episodeNumber.matchesExactDouble(episodeDecimalHint) || it.sort.matchesExactDouble(episodeDecimalHint) }
            .ifEmpty { sp.filter { it.episodeNumber.matchesExactDouble(episodeDecimalHint) || it.sort.matchesExactDouble(episodeDecimalHint) } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (localEpisodeNumber == 0L && allowZero) {
        val regular = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }
        val sp = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_SP_EPISODE_TYPE }
        val matches = regular.filter { it.episodeNumber.matchesExactDouble(0.0) || it.sort.matchesExactDouble(0.0) }
            .ifEmpty { sp.filter { it.episodeNumber.matchesExactDouble(0.0) || it.sort.matchesExactDouble(0.0) } }
        return when (matches.size) {
            0 -> BangumiEpisodeMapping.NotFound
            1 -> BangumiEpisodeMapping.Mapped(matches.single())
            else -> BangumiEpisodeMapping.Conflict
        }
    }
    if (localEpisodeNumber <= 0) return BangumiEpisodeMapping.InvalidLocalEpisode
    val regularEpisodes = remoteEpisodes.filter { it.id > 0L && it.type == BANGUMI_REGULAR_EPISODE_TYPE }

    fun matchesByEp(coordinate: Long): List<BangumiEpisodeRef> = regularEpisodes.filter { episode ->
        episode.episodeNumber.toExactPositiveLong() == coordinate
    }

    fun matchesBySort(coordinate: Long): List<BangumiEpisodeRef> = regularEpisodes.filter { episode ->
        episode.sort.toExactPositiveLong() == coordinate
    }

    var matches = if (bangumiOffset < 0L) {
        val shifted = localEpisodeNumber + bangumiOffset
        if (shifted > 0L) matchesByEp(shifted) else emptyList()
    } else {
        emptyList()
    }
    if (matches.isEmpty()) matches = matchesByEp(localEpisodeNumber)
    // next.bgm.tv/p1 剧集接口省略 ep 字段仅返回 sort：当所有正片均无 ep 时安全按 sort 及相对集号映射
    if (matches.isEmpty() && regularEpisodes.isNotEmpty() && regularEpisodes.all { it.episodeNumber == null }) {
        if (bangumiOffset < 0L) {
            val shifted = localEpisodeNumber + bangumiOffset
            if (shifted > 0L) matches = matchesBySort(shifted)
        }
        if (matches.isEmpty()) matches = matchesBySort(localEpisodeNumber)
        if (matches.isEmpty()) {
            val minSort = regularEpisodes.mapNotNull { it.sort.toExactPositiveLong() }.minOrNull()
            if (minSort != null && minSort > 1L) {
                matches = matchesBySort(minSort + localEpisodeNumber - 1L)
            }
        }
    }
    if (matches.isEmpty() && allowCumulativeSortFallback) matches = matchesBySort(localEpisodeNumber)
    if (matches.isEmpty() && allowCumulativeSortFallback && siblingMinEpisode != null && siblingMinEpisode > 1) {
        val relative = localEpisodeNumber - siblingMinEpisode.toLong() + 1L
        val maxEp = regularEpisodes.mapNotNull { it.episodeNumber.toExactPositiveLong() }.maxOrNull() ?: 0L
        if (relative in 1L..maxEp) matches = matchesByEp(relative)
    }

    return when (matches.size) {
        0 -> BangumiEpisodeMapping.NotFound
        1 -> BangumiEpisodeMapping.Mapped(matches.single())
        else -> BangumiEpisodeMapping.Conflict
    }
}

private const val BANGUMI_REGULAR_EPISODE_TYPE = 0
private const val BANGUMI_SP_EPISODE_TYPE = 1
