package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import android.content.Context
import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentAuthor
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentGranularity
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentReply
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentTarget
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ext.comment.android.SafeCommentImagePipeline
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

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
        if (subjectId.isNullOrBlank() || loadError != null) return
        if (source.capabilities.granularity == CommentGranularity.SUBJECT_ONLY) {
            val target = CommentTarget.Subject(subjectId!!)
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

@Composable
internal fun CommentAutoLoadEffect(
    state: CommentUiState,
    listState: LazyListState,
    enabled: Boolean = true,
) {
    LaunchedEffect(listState, enabled, state.hasMore, state.loadError, state.subjectId, state.selectedLocalEpisodeId) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            shouldAutoLoadComments(lastVisibleIndex, layoutInfo.totalItemsCount) &&
                state.hasMore &&
                state.loadError == null &&
                !state.loadingMore
        }.distinctUntilChanged().collect { shouldLoad ->
            if (shouldLoad) state.loadMore()
        }
    }
}

@Composable
private fun CommentThreadRow(
    thread: CommentThread,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    isTv: Boolean,
    itemFocusRequester: FocusRequester? = null,
    onItemFocused: (() -> Unit)? = null,
) {
    var repliesExpanded by remember(thread.id) { mutableStateOf(false) }
    val visibleReplies = if (repliesExpanded) thread.replies else thread.replies.take(COLLAPSED_REPLY_COUNT)
    val subColor = MaterialTheme.colorScheme.onSurfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val hasInteractiveChildren = remember(thread, repliesExpanded) {
        commentThreadHasInteractiveChildren(thread, visibleReplies)
    }
    val context = LocalContext.current
    val fallbackAuthorName = stringResource(R.string.cm_anonymous_user)
    CommentRowShell(
        author = thread.author,
        authorFallbackName = fallbackAuthorName,
        time = relativeCommentTime(thread.createdAtSeconds, context),
        trailing = thread.reactionCount.takeIf { it > 0 }?.let { stringResource(R.string.cm_likes, it) },
        sourceId = sourceId,
        mediaPolicy = mediaPolicy,
        imagePipeline = imagePipeline,
        isTv = isTv,
        hasInteractiveChildren = hasInteractiveChildren,
        itemFocusRequester = itemFocusRequester,
        onItemFocused = onItemFocused,
    ) {
        CommentRichTextBlock(
            richText = thread.content,
            key = "thread-${thread.id}",
            sourceId = sourceId,
            mediaPolicy = mediaPolicy,
            imagePipeline = imagePipeline,
            publishImage = publishImage,
            isTv = isTv,
        )
        if (visibleReplies.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visibleReplies.forEach { reply ->
                    val replyAuthorName = reply.author.displayName.ifBlank { fallbackAuthorName }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CommentAvatar(
                            author = reply.author,
                            authorFallbackName = fallbackAuthorName,
                            size = if (isTv) 32.dp else 28.dp,
                            sourceId = sourceId,
                            mediaPolicy = mediaPolicy,
                            imagePipeline = imagePipeline,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    replyAuthorName,
                                    modifier = Modifier.weight(1f),
                                    style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    relativeCommentTime(reply.createdAtSeconds, context),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = subColor,
                                )
                            }
                            reply.replyToAuthorName?.let {
                                Text(
                                    stringResource(R.string.cm_reply_to, it),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = primaryColor,
                                )
                            }
                            CommentRichTextBlock(
                                richText = reply.content,
                                key = "reply-${reply.id}",
                                sourceId = sourceId,
                                mediaPolicy = mediaPolicy,
                                imagePipeline = imagePipeline,
                                publishImage = publishImage,
                                small = true,
                                isTv = isTv,
                            )
                        }
                    }
                }
                if (thread.replies.size > COLLAPSED_REPLY_COUNT) {
                    TextButton(
                        onClick = { repliesExpanded = !repliesExpanded },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(
                            if (repliesExpanded) {
                                stringResource(R.string.cm_collapse_replies)
                            } else {
                                stringResource(R.string.cm_expand_replies, thread.replies.size - COLLAPSED_REPLY_COUNT)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CommentRowShell(
    author: CommentAuthor,
    authorFallbackName: String,
    time: String,
    trailing: String?,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    isTv: Boolean = false,
    hasInteractiveChildren: Boolean = false,
    itemFocusRequester: FocusRequester? = null,
    onItemFocused: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val primaryText = MaterialTheme.colorScheme.onSurface
    val secondaryText = MaterialTheme.colorScheme.onSurfaceVariant
    val resolvedName = author.displayName.ifBlank { authorFallbackName }
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (isTv) {
                    Modifier
                        .focusGroup()
                        .then(if (itemFocusRequester != null) Modifier.focusRequester(itemFocusRequester) else Modifier)
                        .then(if (onItemFocused != null) Modifier.onFocusChanged { if (it.hasFocus) onItemFocused() } else Modifier)
                        .tvFocusHighlight()
                } else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CommentAvatar(
            author = author,
            authorFallbackName = authorFallbackName,
            size = if (isTv) 44.dp else 40.dp,
            sourceId = sourceId,
            mediaPolicy = mediaPolicy,
            imagePipeline = imagePipeline,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (isTv && !hasInteractiveChildren) Modifier.focusable() else Modifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    resolvedName,
                    modifier = Modifier.weight(1f),
                    style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(time, style = MaterialTheme.typography.labelSmall, color = secondaryText)
                trailing?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
            content()
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun CommentAvatar(
    author: CommentAuthor,
    authorFallbackName: String,
    size: Dp,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
) {
    val resolvedName = author.displayName.ifBlank { authorFallbackName }
    val avatarUrl = author.avatarUrl
    val bytes by produceState<ByteArray?>(initialValue = null, avatarUrl, sourceId, mediaPolicy, imagePipeline) {
        value = avatarUrl?.let { imagePipeline.loadAvatar(sourceId, it, mediaPolicy) }
    }
    val platformContext = LocalPlatformContext.current
    val imageRequest = remember(bytes, platformContext) {
        bytes?.let {
            ImageRequest.Builder(platformContext)
                .data(it)
                .size(256, 256)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        }
    }
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            resolvedName.firstOrNull()?.toString() ?: "?",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = stringResource(R.string.cm_avatar_cd, resolvedName),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun LazyListScope.commentItems(
    state: CommentUiState,
    sourceDisplayName: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    isTv: Boolean,
    requesterForIndex: ((Int) -> FocusRequester)? = null,
    onItemFocused: ((Int) -> Unit)? = null,
) {
    when {
        state.episodeIndexLoading -> item(key = "cm-index-loading") { CommentLoadingRow() }
        state.loadError != null && !state.isSubjectLevelMode && state.episodeRefs.isEmpty() ->
            item(key = "cm-index-error") { CommentErrorRow(resolveCommentErrorMessage(state), state::refresh) }
        !state.isSubjectLevelMode && state.episodeRefs.isEmpty() && state.comments.isEmpty() && !state.commentsLoading ->
            item(key = "cm-index-empty") { CommentEmptyRow(stringResource(R.string.cm_no_episode_index, sourceDisplayName)) }
        state.comments.isEmpty() && state.commentsLoading ->
            item(key = "cm-comments-loading") { CommentLoadingRow() }
        state.loadError != null && state.comments.isEmpty() ->
            item(key = "cm-comments-error") { CommentErrorRow(resolveCommentErrorMessage(state), state::refresh) }
        state.comments.isEmpty() ->
            item(key = "cm-comments-empty") {
                val mapped = state.currentMappedEpisode()
                CommentEmptyRow(
                    if (!state.isSubjectLevelMode && mapped == null && state.episodeRefs.isNotEmpty()) {
                        stringResource(R.string.cm_episode_unmapped)
                    } else {
                        stringResource(R.string.cm_comments_empty)
                    },
                )
            }
        else -> {
            val visible = state.visibleComments
            itemsIndexed(
                visible,
                key = { _, it -> "cm-thread-${it.id}" },
                contentType = { _, _ -> "cm-thread" },
            ) { idx, thread ->
                CommentThreadRow(
                    thread = thread,
                    sourceId = state.source.sourceId,
                    mediaPolicy = mediaPolicy,
                    imagePipeline = imagePipeline,
                    publishImage = publishImage,
                    isTv = isTv,
                    itemFocusRequester = requesterForIndex?.invoke(idx),
                    onItemFocused = onItemFocused?.let { cb -> { cb(idx) } },
                )
            }
            item(key = "cm-footer") {
                when {
                    state.loadingMore -> CommentLoadingRow()
                    state.loadError != null -> CommentErrorRow(
                        message = resolveCommentErrorMessage(state),
                        retry = if (state.hasMore && state.source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED) {
                            state::loadMore
                        } else {
                            state::refresh
                        },
                    )
                    state.hasMore && state.source.capabilities.paginationMode == CommentPaginationMode.CURSOR_PAGED -> {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            OutlinedButton(onClick = state::loadMore, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.cm_load_more))
                            }
                        }
                    }
                    !state.hasMore -> {
                        Text(
                            stringResource(R.string.cm_all_shown, state.comments.size),
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
internal fun EpisodeCommentPanel(
    state: CommentUiState,
    configured: Boolean,
    listState: LazyListState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    sourceDisplayName: String,
    enabledSources: List<Pair<String, String>>,
    activeSourceId: String,
    onSwitchSource: (String) -> Unit,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    modifier: Modifier = Modifier,
    attributionSummary: String? = null,
    isManuallyCleared: Boolean = false,
    isLowConfidence: Boolean = false,
    attributionTimedOut: Boolean = false,
    suggestedCandidates: List<io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate> = emptyList(),
    onSelectSuggestedCandidate: ((io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate) -> Unit)? = null,
    isDrawer: Boolean = false,
    isTv: Boolean = false,
    collapsible: Boolean = !isDrawer,
    onChangeSubject: (() -> Unit)? = null,
    onClearMatch: (() -> Unit)? = null,
    onResetAutoMatch: (() -> Unit)? = null,
    onRetryAttribution: (() -> Unit)? = null,
    onSelectRemoteEpisode: ((CommentEpisodeRef) -> Unit)? = null,
    onCloseDrawer: (() -> Unit)? = null,
) {
    val effectiveExpanded = expanded || isDrawer || !collapsible
    val scope = rememberCoroutineScope()
    CommentAutoLoadEffect(state, listState, enabled = configured && effectiveExpanded)
    var pullRefreshRequested by remember { mutableStateOf(false) }
    var showEpisodePicker by remember { mutableStateOf(false) }
    var showSourcePicker by remember { mutableStateOf(false) }
    val pullRefreshLoading = state.episodeIndexLoading || state.commentsLoading
    LaunchedEffect(pullRefreshRequested, pullRefreshLoading) {
        if (pullRefreshRequested && !pullRefreshLoading) pullRefreshRequested = false
    }

    val itemFocusRequesters = remember(state.subjectId, state.selectedLocalEpisodeId, activeSourceId) {
        mutableMapOf<Int, FocusRequester>()
    }
    var pendingTvFocusIndex by remember { mutableStateOf<Int?>(null) }
    var tvInitialFocusDone by remember(state.subjectId, state.selectedLocalEpisodeId, activeSourceId) { mutableStateOf(false) }
    var userFocusedItemInList by remember(state.subjectId, state.selectedLocalEpisodeId, activeSourceId) { mutableStateOf(false) }
    var userInteractedToolbar by remember(state.subjectId, state.selectedLocalEpisodeId, activeSourceId) { mutableStateOf(false) }

    val selectableEpisodes = if (state.isSubjectLevelMode) emptyList() else state.episodeRefs
    val mappedEpisode = state.currentMappedEpisode()
    val supportedSorts = remember(state.source.capabilities.supportedSorts) {
        CommentSortOrder.entries.filter { it in state.source.capabilities.supportedSorts }
    }

    LaunchedEffect(isTv, isDrawer, state.commentsLoading, state.visibleComments.size) {
        if (isTv && isDrawer && !tvInitialFocusDone && !state.commentsLoading && state.visibleComments.isNotEmpty()) {
            tvInitialFocusDone = true
            withFrameNanos { }
            withFrameNanos { }
            if (!userFocusedItemInList && !userInteractedToolbar) {
                runCatching { itemFocusRequesters[0]?.requestFocus() }
            }
        }
    }

    LaunchedEffect(pendingTvFocusIndex) {
        val target = pendingTvFocusIndex ?: return@LaunchedEffect
        val maxIdx = (state.visibleComments.size - 1).coerceAtLeast(0)
        val clamped = target.coerceIn(0, maxIdx)
        listState.scrollToItem(clamped)
        withFrameNanos { }
        withFrameNanos { }
        runCatching { itemFocusRequesters[clamped]?.requestFocus() }
        pendingTvFocusIndex = null
    }

    val isCollapsedDock = !isDrawer && collapsible && !effectiveExpanded
    val renderPanelBody: @Composable () -> Unit = {
        val bgColor = when {
            isDrawer -> Color.Transparent
            isCollapsedDock -> UvUDesignTokens.overlay.panelSurface
            else -> MaterialTheme.colorScheme.background
        }
        val fgColor = MaterialTheme.colorScheme.onSurface
        val subColor = MaterialTheme.colorScheme.onSurfaceVariant

        Surface(modifier = modifier, color = bgColor, contentColor = fgColor) {
            Column(
                modifier = if (effectiveExpanded) Modifier.fillMaxSize() else Modifier.fillMaxWidth().navigationBarsPadding(),
            ) {
                if (isCollapsedDock) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (isCollapsedDock) Modifier.heightIn(min = 48.dp) else Modifier)
                        .then(if (!isDrawer && collapsible) Modifier.clickable { onExpandedChange(!expanded) } else Modifier)
                        .focusGroup()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.cm_panel_title),
                            style = if (isTv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                            color = fgColor,
                        )
                        attributionSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (effectiveExpanded && !isTv && onChangeSubject != null) {
                                    MaterialTheme.colorScheme.primary
                                } else subColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = if (effectiveExpanded && !isTv && onChangeSubject != null) {
                                    Modifier.clickable {
                                        userInteractedToolbar = true
                                        onChangeSubject()
                                    }
                                } else Modifier,
                            )
                        }
                    }
                    // 仅当启用 >= 2 个评论源时展示紧凑切源 Pill（单源零额外控件）
                    if (effectiveExpanded && enabledSources.size >= 2) {
                        FilledTonalButton(
                            onClick = {
                                userInteractedToolbar = true
                                showSourcePicker = true
                            },
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 30.dp).tvFocusHighlight(),
                        ) {
                            Text(
                                text = "$sourceDisplayName ▾",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (configured && state.comments.isNotEmpty()) {
                        val displayCount = state.totalCount ?: state.comments.size
                        Text(
                            stringResource(R.string.cm_count_short, displayCount),
                            style = MaterialTheme.typography.labelMedium,
                            color = subColor,
                        )
                    }
                    if (effectiveExpanded) {
                        onChangeSubject?.let { onChange ->
                            IconButton(
                                onClick = { userInteractedToolbar = true; onChange() },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = stringResource(R.string.cm_cd_change_subject, sourceDisplayName),
                                    tint = fgColor,
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                userInteractedToolbar = true
                                if (state.subjectId != null && !pullRefreshLoading) state.refresh()
                            },
                            enabled = isTv || (state.subjectId != null && !pullRefreshLoading),
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.cm_cd_refresh), tint = fgColor)
                        }
                    }
                    if (isDrawer && onCloseDrawer != null) {
                        IconButton(onClick = onCloseDrawer, modifier = Modifier.tvFocusHighlight()) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cm_cd_close_drawer), tint = fgColor)
                        }
                    } else if (!isDrawer && collapsible) {
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                            contentDescription = if (expanded) stringResource(R.string.cm_cd_collapse) else stringResource(R.string.cm_cd_expand),
                            tint = subColor,
                        )
                    }
                }

                // 选集纠偏（仅分集模式显示）+ 排序条
                if (effectiveExpanded && configured && state.subjectId != null &&
                    (selectableEpisodes.isNotEmpty() || (state.comments.isNotEmpty() && supportedSorts.size > 1))
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup().padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (selectableEpisodes.isNotEmpty()) {
                            val epChipLabel = formatEpisodePickerChipLabel(mappedEpisode)
                            FilledTonalButton(
                                onClick = { userInteractedToolbar = true; showEpisodePicker = true },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (mappedEpisode == null) {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = if (mappedEpisode == null) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else MaterialTheme.colorScheme.onSecondaryContainer,
                                ),
                                modifier = Modifier.weight(1f, fill = false).defaultMinSize(minWidth = 1.dp, minHeight = 32.dp).tvFocusHighlight(),
                            ) {
                                Text(epChipLabel, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (state.comments.isNotEmpty() && supportedSorts.size > 1) {
                            supportedSorts.forEach { order ->
                                val selected = state.sortOrder == order
                                FilledTonalButton(
                                    onClick = {
                                        userInteractedToolbar = true
                                        state.updateSortOrder(order)
                                        scope.launch { listState.scrollToItem(0) }
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    colors = if (selected) {
                                        ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    } else {
                                        ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp).tvFocusHighlight(),
                                ) {
                                    Text(
                                        text = stringResource(order.labelRes()),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }

                if (effectiveExpanded) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (!configured) {
                        Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(20.dp),
                            ) {
                                CircularProgressIndicator(Modifier.size(24.dp))
                                Text(
                                    text = stringResource(R.string.cm_identifying),
                                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                    color = subColor,
                                )
                                onChangeSubject?.let { onChange ->
                                    TextButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                        Text(stringResource(R.string.cm_manual_bind))
                                    }
                                }
                            }
                        }
                    } else {
                        val commentList: @Composable (Modifier) -> Unit = { listModifier ->
                            val pagedModifier = if (isTv) {
                                listModifier.onPreviewKeyEvent { keyEvent ->
                                    val native = keyEvent.nativeKeyEvent
                                    if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                                    val count = state.visibleComments.size
                                    if (count <= 0) return@onPreviewKeyEvent false
                                    val step = listState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(3)
                                    when (native.keyCode) {
                                        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                                            pendingTvFocusIndex = (listState.firstVisibleItemIndex - step).coerceAtLeast(0)
                                            true
                                        }
                                        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                                            if (state.hasMore && listState.firstVisibleItemIndex + step >= count - 2) {
                                                state.loadMore()
                                            }
                                            val maxIdx = (state.visibleComments.size - 1).coerceAtLeast(0)
                                            pendingTvFocusIndex = (listState.firstVisibleItemIndex + step).coerceAtMost(maxIdx)
                                            true
                                        }
                                        else -> false
                                    }
                                }
                            } else listModifier

                            LazyColumn(state = listState, modifier = pagedModifier) {
                                if (state.subjectId == null) {
                                    item(key = "cm-no-link") {
                                        val maxChips = if (isTv) 2 else 3
                                        val inlineCandidates = if (isManuallyCleared) emptyList() else suggestedCandidates.take(maxChips)
                                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text(
                                                text = when {
                                                    isManuallyCleared -> stringResource(R.string.cm_cleared_body)
                                                    isLowConfidence && inlineCandidates.isNotEmpty() ->
                                                        stringResource(R.string.cm_low_confidence_skipped)
                                                    attributionTimedOut -> stringResource(R.string.cm_attribution_timeout_body)
                                                    else -> stringResource(R.string.cm_no_subject_linked, sourceDisplayName)
                                                },
                                                style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                                color = subColor,
                                            )
                                            if (inlineCandidates.isNotEmpty() && onSelectSuggestedCandidate != null) {
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                                    modifier = Modifier.focusGroup(),
                                                ) {
                                                    inlineCandidates.forEach { cand ->
                                                        FilledTonalButton(
                                                            onClick = { onSelectSuggestedCandidate(cand) },
                                                            modifier = Modifier.tvFocusHighlight(),
                                                        ) {
                                                            Text(cand.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    }
                                                }
                                            }
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.focusGroup(),
                                            ) {
                                                if (attributionTimedOut && !isManuallyCleared && onRetryAttribution != null) {
                                                    FilledTonalButton(onClick = onRetryAttribution, modifier = Modifier.tvFocusHighlight()) {
                                                        Text(stringResource(R.string.cm_retry_identify_action))
                                                    }
                                                }
                                                onChangeSubject?.let { onChange ->
                                                    FilledTonalButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                                        Text(stringResource(R.string.cm_search_and_bind))
                                                    }
                                                }
                                                if (isManuallyCleared) {
                                                    onResetAutoMatch?.let { onReset ->
                                                        OutlinedButton(onClick = onReset, modifier = Modifier.tvFocusHighlight()) {
                                                            Text(stringResource(R.string.cm_reset_auto_action))
                                                        }
                                                    }
                                                } else {
                                                    onClearMatch?.let { onClear ->
                                                        OutlinedButton(onClick = onClear, modifier = Modifier.tvFocusHighlight()) {
                                                            Text(stringResource(R.string.cm_clear_action))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    commentItems(
                                        state = state,
                                        sourceDisplayName = sourceDisplayName,
                                        mediaPolicy = mediaPolicy,
                                        imagePipeline = imagePipeline,
                                        publishImage = publishImage,
                                        isTv = isTv,
                                        requesterForIndex = if (isTv) {
                                            { idx -> itemFocusRequesters.getOrPut(idx) { FocusRequester() } }
                                        } else null,
                                        onItemFocused = if (isTv) {
                                            { userFocusedItemInList = true }
                                        } else null,
                                    )
                                }
                            }
                        }
                        if (isTv || state.subjectId == null) {
                            commentList(Modifier.fillMaxWidth().weight(1f))
                        } else {
                            PullToRefreshBox(
                                isRefreshing = pullRefreshRequested && pullRefreshLoading,
                                onRefresh = {
                                    if (!pullRefreshLoading) {
                                        pullRefreshRequested = true
                                        state.refresh()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                            ) {
                                commentList(Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }

    if (isCollapsedDock) {
        UvUPlayerOverlayTheme(isTv = false) { renderPanelBody() }
    } else {
        renderPanelBody()
    }

    if (showEpisodePicker && selectableEpisodes.isNotEmpty()) {
        CommentEpisodePickerDialog(
            sourceDisplayName = sourceDisplayName,
            episodes = selectableEpisodes,
            currentEpisodeId = mappedEpisode?.id,
            onSelect = { ep ->
                showEpisodePicker = false
                state.selectRemoteEpisode(ep)
                onSelectRemoteEpisode?.invoke(ep)
                scope.launch { listState.scrollToItem(0) }
            },
            onDismiss = { showEpisodePicker = false },
        )
    }

    if (showSourcePicker && enabledSources.size >= 2) {
        CommentSourcePickerDialog(
            sources = enabledSources,
            activeSourceId = activeSourceId,
            onSelect = { id ->
                showSourcePicker = false
                if (id != activeSourceId) onSwitchSource(id)
            },
            onDismiss = { showSourcePicker = false },
        )
    }
}

@Composable
private fun CommentSourcePickerDialog(
    sources: List<Pair<String, String>>,
    activeSourceId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 420.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(16.dp).focusGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.cm_pick_source_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                sources.forEach { (id, label) ->
                    val current = id == activeSourceId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (current) Modifier.background(
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                    RoundedCornerShape(8.dp),
                                ) else Modifier,
                            )
                            .tvFocusHighlight()
                            .clickable { onSelect(id) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.cm_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun CommentEpisodePickerDialog(
    sourceDisplayName: String,
    episodes: List<CommentEpisodeRef>,
    currentEpisodeId: String?,
    onSelect: (CommentEpisodeRef) -> Unit,
    onDismiss: () -> Unit,
) {
    val windowHeightDp = rememberWindowContainerHeightDp()
    val maxHeight = (windowHeightDp * 0.80f).coerceIn(240.dp, 500.dp)
    val initialFocusRequester = remember { FocusRequester() }
    val selectedIdx = remember(episodes, currentEpisodeId) {
        episodes.indexOfFirst { it.id == currentEpisodeId }.takeIf { it >= 0 } ?: 0
    }
    val pickerListState = rememberLazyListState(initialFirstVisibleItemIndex = (selectedIdx - 1).coerceAtLeast(0))
    LaunchedEffect(selectedIdx) {
        pickerListState.scrollToItem((selectedIdx - 1).coerceAtLeast(0))
        withFrameNanos { }
        withFrameNanos { }
        runCatching { initialFocusRequester.requestFocus() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .heightIn(min = 220.dp, max = maxHeight),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(16.dp).focusGroup()) {
                Text(
                    stringResource(R.string.cm_pick_episode_title, sourceDisplayName),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(8.dp))
                LazyColumn(
                    state = pickerListState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    itemsIndexed(episodes, key = { _, ep -> ep.id }) { idx, ep ->
                        val isCurrent = ep.id == currentEpisodeId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (isCurrent) Modifier.background(
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                        RoundedCornerShape(8.dp),
                                    ) else Modifier,
                                )
                                .then(if (idx == selectedIdx) Modifier.focusRequester(initialFocusRequester) else Modifier)
                                .tvFocusHighlight()
                                .clickable { onSelect(ep) }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (ep.isSpecial) {
                                Text("[SP]", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                text = formatEpisodeRowLabel(ep),
                                modifier = Modifier.weight(1f),
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (ep.commentCount > 0) {
                                Text(
                                    text = stringResource(R.string.cm_count_short, ep.commentCount),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.cm_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun resolveCommentErrorMessage(state: CommentUiState): String {
    val raw = state.loadErrorRawDetail
    if (!raw.isNullOrBlank()) {
        val lower = raw.lowercase(Locale.ROOT)
        when {
            "temporarily unavailable" in lower -> return stringResource(R.string.cm_error_service_unavailable)
            "timed out" in lower || "timeout" in lower -> return stringResource(R.string.cm_error_timeout)
            "429" in lower || "rate limit" in lower -> return stringResource(R.string.cm_error_rate_limited)
        }
        return raw
    }
    return when (state.loadErrorKind) {
        CommentLoadFailureKind.EPISODE_INDEX -> stringResource(R.string.cm_load_index_failed)
        CommentLoadFailureKind.COMMENTS -> stringResource(R.string.cm_load_comments_failed)
        null -> state.loadError.orEmpty()
    }
}

private fun formatEpisodeSortNumber(sort: Double): String {
    val intVal = sort.toInt()
    return if (abs(sort - intVal) < 1e-6) intVal.toString() else sort.toString()
}

@Composable
private fun formatEpisodePickerChipLabel(ep: CommentEpisodeRef?): String {
    if (ep == null) return stringResource(R.string.cm_ep_chip_unmatched)
    val num = formatEpisodeSortNumber(ep.sort)
    return if (ep.isSpecial) stringResource(R.string.cm_ep_chip_sp, num) else stringResource(R.string.cm_ep_chip_normal, num)
}

@Composable
private fun formatEpisodeRowLabel(ep: CommentEpisodeRef): String {
    val num = formatEpisodeSortNumber(ep.sort)
    val prefix = if (ep.isSpecial) "SP $num" else stringResource(R.string.cm_ep_row_normal, num)
    return if (ep.title.isNotBlank()) "$prefix  ${ep.title}" else prefix
}

internal fun relativeCommentTime(seconds: Long, context: Context? = null): String {
    if (seconds <= 0) {
        return context?.localizedStringOrFallback(R.string.cm_time_unknown, "Unknown time") ?: "Unknown time"
    }
    val delta = (System.currentTimeMillis() / 1000 - seconds).coerceAtLeast(0)
    return when {
        delta < 60 -> context?.localizedStringOrFallback(R.string.cm_time_just_now, "Just now") ?: "Just now"
        delta < 3600 -> {
            val mins = delta / 60
            context?.localizedStringOrFallback(R.string.cm_time_minutes_ago, "${mins}m ago", mins) ?: "${mins}m ago"
        }
        delta < 86_400 -> {
            val hours = delta / 3600
            context?.localizedStringOrFallback(R.string.cm_time_hours_ago, "${hours}h ago", hours) ?: "${hours}h ago"
        }
        delta < 259_200 -> {
            val days = delta / 86_400
            context?.localizedStringOrFallback(R.string.cm_time_days_ago, "${days}d ago", days) ?: "${days}d ago"
        }
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(seconds * 1000L))
    }
}

@Composable
internal fun CommentLoadingRow() {
    Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) {
        CircularProgressIndicator(Modifier.size(24.dp))
    }
}

@Composable
internal fun CommentErrorRow(message: String, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = retry, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.cm_retry))
        }
    }
}

@Composable
internal fun CommentEmptyRow(message: String) {
    Text(message, Modifier.fillMaxWidth().padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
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

private const val COLLAPSED_REPLY_COUNT = 3
private const val COMMENT_AUTO_LOAD_THRESHOLD = 4
internal const val COMMENT_BATCH_SIZE = 20
