package io.github.beingnoability.uvuplayer.bangumi.comment

import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCatalog
import io.github.beingnoability.uvuplayer.bangumi.BangumiEndpointConfig
import io.github.beingnoability.uvuplayer.bangumi.BangumiGatewayRequestGate
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionRequest
import io.github.beingnoability.uvuplayer.bangumi.StandaloneBangumiAttributionResolver
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionRequest
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.comment.contract.CommentAuthor
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageRenderConfig
import io.github.beingnoability.uvuplayer.comment.contract.CommentReply
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.comment.contract.CommentThread
import io.github.beingnoability.uvuplayer.domain.CrossSourceHintKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

const val DEFAULT_COMMENT_PROVIDER_ID: String = "bangumi"

/**
 * Bangumi 评论后端实现：
 * 完整封装 [BangumiCatalog]、[BangumiCommentProviderContract]、[StandaloneBangumiAttributionResolver]
 * 与 [BangumiAttributionCacheRepository]，对外仅暴露平台无关的 [CommentSourceBackend] 契约。
 */
class BangumiCommentBackend(
    private val catalog: BangumiCatalog,
    private val commentProvider: BangumiCommentProviderContract,
    private val cacheRepository: BangumiAttributionCacheRepository,
    private val endpoints: BangumiEndpointConfig = OFFICIAL_BANGUMI_ENDPOINTS,
    private val allowCustomImageTls: Boolean = false,
    observeScope: CoroutineScope? = null,
    override val displayName: String = "Bangumi",
) : CommentSourceBackend {

    override val providerId: String = DEFAULT_COMMENT_PROVIDER_ID
    override val supportsDirectSubjectIdSearch: Boolean = true

    private val resolver = StandaloneBangumiAttributionResolver(
        catalog = catalog,
        commentProvider = commentProvider,
        cacheRepository = cacheRepository,
    )

    private val mutableImageRenderConfig = MutableStateFlow(
        buildImageRenderConfig(usedOfficialFallback = commentProvider.usedOfficialFallbackFlow.value),
    )
    override val imageRenderConfigFlow: StateFlow<CommentImageRenderConfig> = mutableImageRenderConfig.asStateFlow()

    init {
        observeScope?.launch {
            commentProvider.usedOfficialFallbackFlow.collect { usedOfficialFallback ->
                mutableImageRenderConfig.value = buildImageRenderConfig(usedOfficialFallback)
            }
        }
    }

    override suspend fun resolveAttribution(request: CommentAttributionRequest): CommentAttributionResult {
        val manualSubjectLong = request.manualSubjectId?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val externalSubjectLong = request.externalIds["bangumi"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val hintTitle = request.externalHints[CrossSourceHintKeys.SERIES_TITLE]?.trim()?.takeIf { it.isNotEmpty() }
        val hintBangumiUrl = request.externalHints[CrossSourceHintKeys.BANGUMI_URL]?.trim()?.takeIf { it.isNotEmpty() }

        val raw = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = request.cacheKey,
                fileName = request.fileName,
                dandanAnimeTitle = hintTitle,
                dandanBangumiUrl = hintBangumiUrl,
                episodeHint = request.episodeHint,
                seasonHint = request.seasonHint,
                externalSubjectId = externalSubjectLong,
                manualSubjectId = manualSubjectLong,
                signals = request.signals,
                folderCacheKey = request.folderCacheKey,
            ),
        )
        val crossHints = buildMap {
            raw.subjectId?.takeIf { it > 0L }?.let { put(CrossSourceHintKeys.BANGUMI_SUBJECT_ID, it.toString()) }
            raw.animeTitle?.takeIf { it.isNotBlank() }?.let { put(CrossSourceHintKeys.SERIES_TITLE, it) }
        }
        return CommentAttributionResult(
            providerId = providerId,
            subjectId = raw.subjectId?.takeIf { it > 0L }?.toString(),
            episodeId = raw.episodeId?.takeIf { it > 0L }?.toString(),
            episodeSort = raw.episodeSort,
            episodeTitle = raw.episodeTitle,
            subjectTitle = raw.animeTitle,
            source = raw.source.toCommentSource(),
            conflict = raw.conflict,
            candidates = raw.candidates.map(BangumiCandidate::toCommentCandidate),
            crossSourceHints = crossHints,
        )
    }

    override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return emptyList()
        val subjectId = trimmed.toLongOrNull()
        val found = if (subjectId != null && subjectId > 0L) {
            listOfNotNull(catalog.getSubject(subjectId))
        } else {
            catalog.search(trimmed, limit = limit, types = listOf(2, 6))
        }
        return found.map(BangumiCandidate::toCommentCandidate)
    }

    override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> {
        val numericId = subjectId.toLongOrNull()?.takeIf { it > 0L } ?: return emptyList()
        // 仅暴露正片 (type=0) 与特别篇 SP (type=1) 供选集与映射，过滤 OP/ED/PV
        return commentProvider.resolveEpisodes(numericId, refresh)
            .filter { it.type == 0 || it.type == 1 }
            .map(BangumiEpisodeRef::toCommentEpisodeRef)
    }

    override suspend fun getEpisodeComments(episodeId: String, refresh: Boolean): List<CommentThread> {
        val numericId = episodeId.toLongOrNull()?.takeIf { it > 0L } ?: return emptyList()
        val threads = commentProvider.getEpisodeComments(numericId, refresh)
        mutableImageRenderConfig.value = buildImageRenderConfig(commentProvider.usedOfficialFallbackFlow.value)
        return threads.map(BangumiEpisodeCommentThread::toCommentThread)
    }

    override fun mapLocalEpisode(
        localEpisodeNumber: Long,
        remoteEpisodes: List<CommentEpisodeRef>,
        episodeOffset: Long,
    ): CommentEpisodeMapping {
        val bgmRefs = remoteEpisodes.mapNotNull { ref ->
            val numId = ref.id.toLongOrNull()?.takeIf { it > 0L } ?: return@mapNotNull null
            BangumiEpisodeRef(
                id = numId,
                type = if (ref.isSpecial) 1 else 0,
                sort = ref.sort,
                episodeNumber = ref.episodeNumber,
                title = ref.title,
                commentCount = ref.commentCount,
            )
        }
        return when (val mapped = mapBangumiEpisode(localEpisodeNumber, bgmRefs, episodeOffset)) {
            is BangumiEpisodeMapping.Mapped -> CommentEpisodeMapping.Mapped(mapped.episode.toCommentEpisodeRef())
            BangumiEpisodeMapping.InvalidLocalEpisode -> CommentEpisodeMapping.InvalidLocalEpisode
            BangumiEpisodeMapping.NotFound -> CommentEpisodeMapping.NotFound
            BangumiEpisodeMapping.Conflict -> CommentEpisodeMapping.Conflict
        }
    }

    override suspend fun saveManualEpisodeSelection(
        cacheKey: String,
        subjectId: String,
        subjectTitle: String,
        episode: CommentEpisodeRef,
    ) {
        val subjectLong = subjectId.toLongOrNull()?.takeIf { it > 0L } ?: return
        val episodeLong = episode.id.toLongOrNull()?.takeIf { it > 0L }
        cacheRepository.save(
            cacheKey = cacheKey,
            subjectId = subjectLong,
            animeTitle = subjectTitle,
            manual = true,
            episodeId = episodeLong,
            episodeSort = episode.sort,
            episodeTitle = episode.title.takeIf { it.isNotBlank() },
        )
    }

    override suspend fun saveExplicitEmpty(
        cacheKey: String,
        folderCacheKey: String?,
    ) {
        cacheRepository.saveExplicitEmpty(cacheKey)
        if (!folderCacheKey.isNullOrBlank()) {
            cacheRepository.clearFolderIfAuto(folderCacheKey)
        }
    }

    override suspend fun clearManualOverride(cacheKey: String) {
        cacheRepository.clear(cacheKey)
    }

    override suspend fun clearMemoryCache() {
        commentProvider.clear()
    }

    private fun buildImageRenderConfig(usedOfficialFallback: Boolean): CommentImageRenderConfig {
        val gatewayFallbackActive = endpoints.preset == BangumiSourcePreset.GATEWAY &&
            (BangumiGatewayRequestGate.isGatewayCircuitOpen() || usedOfficialFallback)
        val effectiveEmojiBase = if (gatewayFallbackActive) {
            OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl
        } else {
            endpoints.imageBaseUrl
        }
        val effectiveAllowedHosts = if (gatewayFallbackActive) {
            endpoints.allowedAvatarHosts + OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts
        } else {
            endpoints.allowedAvatarHosts
        }
        return CommentImageRenderConfig(
            emojiBaseUrl = effectiveEmojiBase,
            allowedImageHosts = effectiveAllowedHosts,
            allowCustomImageTls = allowCustomImageTls,
            resolveEmojiPath = ::bangumiEmojiImagePath,
        )
    }
}

private fun BangumiAttributionSource.toCommentSource(): CommentAttributionSource = when (this) {
    BangumiAttributionSource.MANUAL_OVERRIDE -> CommentAttributionSource.MANUAL_OVERRIDE
    BangumiAttributionSource.MANUAL_EMPTY -> CommentAttributionSource.MANUAL_EMPTY
    BangumiAttributionSource.EXTERNAL_METADATA -> CommentAttributionSource.EXTERNAL_METADATA
    BangumiAttributionSource.LOCAL_CACHE -> CommentAttributionSource.LOCAL_CACHE
    BangumiAttributionSource.DANDAN_BRIDGE -> CommentAttributionSource.CROSS_SOURCE_HINT
    BangumiAttributionSource.BANGUMI_SEARCH -> CommentAttributionSource.CATALOG_SEARCH
}

private fun BangumiCandidate.toCommentCandidate(): CommentSubjectCandidate = CommentSubjectCandidate(
    subjectId = subjectId.toString(),
    title = title,
    originalTitle = originalTitle,
    date = date,
    episodeCount = episodeCount,
)

private fun BangumiEpisodeRef.toCommentEpisodeRef(): CommentEpisodeRef = CommentEpisodeRef(
    id = id.toString(),
    isSpecial = type == 1,
    sort = sort,
    episodeNumber = episodeNumber,
    title = title,
    commentCount = commentCount,
)

private fun BangumiCommentAuthor.toCommentAuthor(): CommentAuthor = CommentAuthor(
    id = id.toString(),
    username = username,
    nickname = nickname,
    signature = signature,
    avatarUrl = avatarUrl,
)

private fun BangumiEpisodeCommentReply.toCommentReply(): CommentReply = CommentReply(
    id = id.toString(),
    author = author.toCommentAuthor(),
    createdAtSeconds = createdAtSeconds,
    content = content,
    relatedCommentId = relatedCommentId.toString(),
    replyToAuthorName = replyToAuthorName,
)

private fun BangumiEpisodeCommentThread.toCommentThread(): CommentThread = CommentThread(
    id = id.toString(),
    author = author.toCommentAuthor(),
    createdAtSeconds = createdAtSeconds,
    content = content,
    replies = replies.map(BangumiEpisodeCommentReply::toCommentReply),
    reactionCount = reactionCount,
)
