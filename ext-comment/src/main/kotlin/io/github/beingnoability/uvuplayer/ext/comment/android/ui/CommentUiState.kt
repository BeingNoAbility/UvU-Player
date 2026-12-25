package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentGranularity
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentReply
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentTarget
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@StringRes
internal fun CommentSortOrder.labelRes(): Int = when (this) {
    CommentSortOrder.DEFAULT -> R.string.cm_sort_default
    CommentSortOrder.HOT -> R.string.cm_sort_hot
    CommentSortOrder.LATEST -> R.string.cm_sort_latest
    CommentSortOrder.TOP_RATED -> R.string.cm_sort_top_rated
}

internal enum class CommentLoadFailureKind {
    EPISODE_INDEX,
    COMMENTS,
}

internal fun sortCommentsLocally(
    comments: List<CommentThread>,
    order: CommentSortOrder,
): List<CommentThread> = when (order) {
    CommentSortOrder.DEFAULT -> comments
    CommentSortOrder.HOT, CommentSortOrder.TOP_RATED -> comments.sortedWith(
        compareByDescending<CommentThread> { it.reactionCount }
            .thenByDescending { it.replies.size }
            .thenByDescending { it.createdAtSeconds },
    )
    CommentSortOrder.LATEST -> comments.sortedByDescending { it.createdAtSeconds }
}

internal data class LocalCommentEpisode(
    val id: Long,
    val number: Long,
    val title: String?,
    val remoteEpisodeId: String? = null,
)

/**
 * 平台无关评论列表状态容器：
 * 仅依赖 [CommentSource]，原生支持 `EPISODE` / `SUBJECT_ONLY` / `BOTH` 双粒度、
 * `ALL_AT_ONCE` 切片披露与 `CURSOR_PAGED` 远端游标分页、以及 `serverSideSort` 服务端排序重拉。
 */
@Stable
internal class CommentUiState(
    val source: CommentSource,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var subjectId by mutableStateOf<String?>(null)
        private set
    var localEpisodes by mutableStateOf<List<LocalCommentEpisode>>(emptyList())
        private set
    var episodeOffset by mutableLongStateOf(0L)
        private set
    var episodeRefs by mutableStateOf<List<CommentEpisodeRef>>(emptyList())
        private set
    var episodeIndexLoading by mutableStateOf(false)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var loadErrorKind by mutableStateOf<CommentLoadFailureKind?>(null)
        private set
    var loadErrorRawDetail by mutableStateOf<String?>(null)
        private set
    var selectedLocalEpisodeId by mutableStateOf<Long?>(null)
        private set
    var comments by mutableStateOf<List<CommentThread>>(emptyList())
        private set
    var sortOrder by mutableStateOf(CommentSortOrder.DEFAULT)
        private set
    var visibleCount by mutableIntStateOf(0)
        private set
    var nextCursor by mutableStateOf<String?>(null)
        private set
    var totalCount by mutableStateOf<Int?>(null)
        private set
    var commentsLoading by mutableStateOf(false)
        private set
    var loadingMore by mutableStateOf(false)
        private set

    val isSubjectLevelMode: Boolean
        get() = source.capabilities.granularity == CommentGranularity.SUBJECT_ONLY ||
            (source.capabilities.granularity == CommentGranularity.BOTH && episodeRefs.isEmpty())

    val sortedComments: List<CommentThread>
        get() = if (source.capabilities.serverSideSort) comments else sortCommentsLocally(comments, sortOrder)

    val visibleComments: List<CommentThread>
        get() = if (source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED) {
            sortedComments
        } else {
            sortedComments.take(visibleCount)
        }

    val hasMore: Boolean
        get() = if (source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED) {
            !nextCursor.isNullOrBlank()
        } else {
            visibleCount < comments.size
        }

    private var activeJob: Job? = null
    private var activeRequestToken = 0L
    private var activeKey: Long? = null
    private var configuration: CommentConfiguration? = null
    private var loadedTarget: CommentTarget? = null
    private val selectedEpisodes = mutableMapOf<Long, Long>()

    fun configure(
        key: Long,
        subject: String?,
        episodes: List<LocalCommentEpisode>,
        active: Boolean,
        preferredEpisodeId: Long? = null,
        episodeOffset: Long = 0L,
    ) {
        val normalizedSubject = subject?.takeIf { it.isNotBlank() }
        val nextConfiguration = CommentConfiguration(
            key = key.takeIf { it > 0 },
            subject = normalizedSubject,
            episodes = episodes,
            preferredEpisodeId = preferredEpisodeId,
            episodeOffset = episodeOffset,
        )
        if (configuration == nextConfiguration) {
            if (active) activate() else deactivate()
            return
        }
        cancelActiveLoad()
        configuration = nextConfiguration
        activeKey = nextConfiguration.key
        subjectId = normalizedSubject
        localEpisodes = episodes
        this.episodeOffset = nextConfiguration.episodeOffset
        selectedLocalEpisodeId = preferredEpisodeId ?: activeKey?.let(selectedEpisodes::get)
        episodeRefs = emptyList()
        comments = emptyList()
        loadedTarget = null
        visibleCount = 0
        nextCursor = null
        totalCount = null
        loadError = null
        loadErrorKind = null
        loadErrorRawDetail = null
        episodeIndexLoading = false
        commentsLoading = false
        loadingMore = false
        if (active) activate()
    }

    fun deactivate() {
        cancelActiveLoad()
    }

    private fun cancelActiveLoad() {
        activeRequestToken++
        activeJob?.cancel()
        activeJob = null
        episodeIndexLoading = false
        commentsLoading = false
        loadingMore = false
    }

    fun updateSortOrder(order: CommentSortOrder) {
        if (sortOrder == order) return
        sortOrder = order
        if (source.capabilities.serverSideSort) {
            cancelActiveLoad()
            comments = emptyList()
            nextCursor = null
            loadedTarget = null
            loadCurrentTargetComments(refresh = false)
        } else {
            visibleCount = comments.size.coerceAtMost(COMMENT_BATCH_SIZE)
        }
    }

    fun selectRemoteEpisode(ref: CommentEpisodeRef) {
        cancelActiveLoad()
        val sortNum = ref.sort.toLong().coerceAtLeast(1L)
        val updated = LocalCommentEpisode(
            id = sortNum,
            number = sortNum,
            title = null,
            remoteEpisodeId = ref.id,
        )
        localEpisodes = listOf(updated)
        activeKey = sortNum
        selectedLocalEpisodeId = sortNum
        selectedEpisodes[sortNum] = sortNum
        configuration = CommentConfiguration(
            key = sortNum,
            subject = subjectId,
            episodes = localEpisodes,
            preferredEpisodeId = sortNum,
            episodeOffset = episodeOffset,
        )
        comments = emptyList()
        loadedTarget = null
        visibleCount = 0
        nextCursor = null
        loadError = null
        loadErrorKind = null
        loadErrorRawDetail = null
        loadCurrentTargetComments(refresh = false)
    }

    fun currentMappedEpisode(): CommentEpisodeRef? {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        return (mappingFor(local) as? CommentEpisodeMapping.Mapped)?.episode
    }

    fun refresh() {
        cancelActiveLoad()
        nextCursor = null
        if (source.capabilities.granularity == CommentGranularity.SUBJECT_ONLY) {
            loadCurrentTargetComments(refresh = true)
        } else if (episodeRefs.isEmpty()) {
            loadEpisodeIndex(refresh = true)
        } else {
            loadCurrentTargetComments(refresh = true)
        }
    }

    fun loadMore() {
        if (source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED) {
            val cursor = nextCursor?.takeIf { it.isNotBlank() } ?: return
            val target = resolveCurrentTarget() ?: return
            if (loadingMore || commentsLoading) return
            loadingMore = true
            val token = ++activeRequestToken
            activeJob = scope.launch {
                try {
                    val res = withContext(ioDispatcher) {
                        runSuspendCatching {
                            source.fetchComments(target = target, sort = sortOrder, cursor = cursor, refresh = false)
                        }
                    }
                    if (activeRequestToken != token) return@launch
                    res.onSuccess { page ->
                        val existingIds = comments.mapTo(HashSet()) { it.id }
                        val appended = page.threads.filter { it.id !in existingIds }
                        comments = comments + appended
                        nextCursor = page.nextCursor?.takeIf { it.isNotBlank() }
                        if (page.totalCount != null) totalCount = page.totalCount
                        visibleCount = comments.size
                    }.onFailure { throwable ->
                        val detail = throwable.message?.takeIf { it.isNotBlank() }?.take(120)
                        loadErrorKind = CommentLoadFailureKind.COMMENTS
                        loadErrorRawDetail = detail
                        loadError = detail ?: "Failed to load more comments"
                    }
                } finally {
                    if (activeRequestToken == token) {
                        loadingMore = false
                        activeJob = null
                    }
                }
            }
        } else {
            visibleCount = (visibleCount + COMMENT_BATCH_SIZE).coerceAtMost(comments.size)
        }
    }

    private fun activate() {
        val currentSubjectId = subjectId?.takeIf { it.isNotBlank() }
        if (currentSubjectId == null || loadError != null) return
        if (source.capabilities.granularity == CommentGranularity.SUBJECT_ONLY) {
            val target = CommentTarget.Subject(currentSubjectId)
            if (loadedTarget != target) loadCurrentTargetComments(refresh = false)
            return
        }
        if (episodeRefs.isEmpty() && loadedTarget == null) {
            loadEpisodeIndex(refresh = false)
        } else {
            val target = resolveCurrentTarget()
            if (target != null && loadedTarget != target) loadCurrentTargetComments(refresh = false)
        }
    }

    private fun loadEpisodeIndex(refresh: Boolean) {
        val subject = subjectId?.takeIf { it.isNotBlank() } ?: return
        if (episodeIndexLoading) return
        episodeIndexLoading = true
        loadError = null
        loadErrorKind = null
        loadErrorRawDetail = null
        val token = ++activeRequestToken
        activeJob = scope.launch {
            var shouldLoadComments = false
            try {
                val result = withContext(ioDispatcher) {
                    if (refresh) runSuspendCatching { source.resetTransientHealth() }
                    runSuspendCatching { source.resolveEpisodes(subject, refresh) }
                }
                if (activeRequestToken != token) return@launch
                result.onSuccess { refs ->
                    episodeRefs = refs
                    if (refs.isEmpty() && source.capabilities.granularity == CommentGranularity.BOTH) {
                        shouldLoadComments = true
                    } else {
                        val cur = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId }
                        if (cur == null || resolveRemoteEpisodeId(cur) == null) {
                            selectedLocalEpisodeId = localEpisodes.firstOrNull { resolveRemoteEpisodeId(it) != null }?.id
                        }
                        selectedLocalEpisodeId?.let { id -> activeKey?.let { selectedEpisodes[it] = id } }
                        shouldLoadComments = selectedLocalEpisodeId != null
                    }
                }.onFailure { throwable ->
                    val detail = throwable.message?.takeIf { it.isNotBlank() }?.take(120)
                    loadErrorKind = CommentLoadFailureKind.EPISODE_INDEX
                    loadErrorRawDetail = detail
                    loadError = detail ?: "Failed to load episode index"
                }
            } finally {
                if (activeRequestToken == token) {
                    episodeIndexLoading = false
                    activeJob = null
                }
            }
            if (activeRequestToken == token && shouldLoadComments) {
                loadCurrentTargetComments(refresh)
            }
        }
    }

    private fun resolveCurrentTarget(): CommentTarget? {
        val subject = subjectId?.takeIf { it.isNotBlank() } ?: return null
        if (isSubjectLevelMode) return CommentTarget.Subject(subject)
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        val remoteId = resolveRemoteEpisodeId(local) ?: return null
        return CommentTarget.Episode(subjectId = subject, episodeId = remoteId)
    }

    private fun loadCurrentTargetComments(refresh: Boolean) {
        val target = resolveCurrentTarget() ?: run {
            comments = emptyList()
            loadedTarget = null
            visibleCount = 0
            nextCursor = null
            loadError = null
            loadErrorKind = null
            loadErrorRawDetail = null
            commentsLoading = false
            return
        }
        if (commentsLoading) return
        commentsLoading = true
        loadError = null
        loadErrorKind = null
        loadErrorRawDetail = null
        val token = ++activeRequestToken
        activeJob = scope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    if (refresh) runSuspendCatching { source.resetTransientHealth() }
                    runSuspendCatching {
                        source.fetchComments(target = target, sort = sortOrder, cursor = null, refresh = refresh)
                    }
                }
                if (activeRequestToken != token) return@launch
                result.onSuccess { page ->
                    comments = page.threads
                    loadedTarget = target
                    nextCursor = page.nextCursor?.takeIf { it.isNotBlank() }
                    totalCount = page.totalCount
                    visibleCount = if (source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED) {
                        page.threads.size
                    } else {
                        page.threads.size.coerceAtMost(COMMENT_BATCH_SIZE)
                    }
                }.onFailure { throwable ->
                    val detail = throwable.message?.takeIf { it.isNotBlank() }?.take(120)
                    loadErrorKind = CommentLoadFailureKind.COMMENTS
                    loadErrorRawDetail = detail
                    loadError = detail ?: "Failed to load comments"
                }
            } finally {
                if (activeRequestToken == token) {
                    commentsLoading = false
                    activeJob = null
                }
            }
        }
    }

    private fun resolveRemoteEpisodeId(local: LocalCommentEpisode): String? =
        local.remoteEpisodeId?.takeIf { it.isNotBlank() }
            ?: (mappingFor(local) as? CommentEpisodeMapping.Mapped)?.episode?.id

    fun mappingFor(local: LocalCommentEpisode): CommentEpisodeMapping {
        val directId = local.remoteEpisodeId?.takeIf { it.isNotBlank() }
        if (directId != null) {
            episodeRefs.firstOrNull { it.id == directId }?.let { return CommentEpisodeMapping.Mapped(it) }
        }
        return source.mapLocalEpisode(local.number, episodeRefs, episodeOffset)
    }

    private data class CommentConfiguration(
        val key: Long?,
        val subject: String?,
        val episodes: List<LocalCommentEpisode>,
        val preferredEpisodeId: Long?,
        val episodeOffset: Long = 0L,
    )
}

internal fun shouldAutoLoadComments(lastVisibleIndex: Int, totalItemsCount: Int): Boolean =
    lastVisibleIndex >= 0 && totalItemsCount > 0 && lastVisibleIndex >= totalItemsCount - COMMENT_AUTO_LOAD_THRESHOLD

internal fun commentThreadHasInteractiveChildren(
    thread: CommentThread,
    visibleReplies: List<CommentReply> = thread.replies.take(COLLAPSED_REPLY_COUNT),
    maxCollapsedChars: Int = 200,
): Boolean {
    if (thread.replies.size > COLLAPSED_REPLY_COUNT) return true
    if (richTextHasInteractiveElement(thread.content, maxCollapsedChars)) return true
    return visibleReplies.any { reply -> richTextHasInteractiveElement(reply.content, maxCollapsedChars) }
}

internal fun richTextHasInteractiveElement(richText: CommentRichText, maxCollapsedChars: Int = 200): Boolean {
    if (richTextPlainLength(richText.nodes) > maxCollapsedChars) return true
    if (containsSpoiler(richText.nodes)) return true
    return splitRichTextSegments(richText.nodes).any { it is RichTextSegment.ImagePart }
}

internal const val COLLAPSED_REPLY_COUNT = 3
internal const val COMMENT_AUTO_LOAD_THRESHOLD = 4
internal const val COMMENT_BATCH_SIZE = 20
