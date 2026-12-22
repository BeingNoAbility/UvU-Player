package io.github.beingnoability.uvuplayer.ui.posterwall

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
import io.github.beingnoability.uvuplayer.comment.contract.CommentAuthor
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageLoader
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageRenderConfig
import io.github.beingnoability.uvuplayer.comment.contract.CommentReply
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichText
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentThread
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatLogDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class CommentSortMode(@param:StringRes val labelRes: Int) {
    DEFAULT(R.string.anime_comment_sort_default),
    HOT(R.string.anime_comment_sort_hot),
    LATEST(R.string.anime_comment_sort_latest),
}

internal enum class CommentLoadFailureKind {
    EPISODE_INDEX,
    EPISODE_COMMENTS,
}

internal fun sortEpisodeComments(
    comments: List<CommentThread>,
    mode: CommentSortMode,
): List<CommentThread> = when (mode) {
    CommentSortMode.DEFAULT -> comments
    CommentSortMode.HOT -> comments.sortedWith(
        compareByDescending<CommentThread> { it.reactionCount }
            .thenByDescending { it.replies.size }
            .thenByDescending { it.createdAtSeconds },
    )
    CommentSortMode.LATEST -> comments.sortedByDescending { it.createdAtSeconds }
}

data class LocalCommentEpisode(
    val id: Long,
    val number: Long,
    val title: String?,
    val remoteEpisodeId: String? = null,
)

/** 平台无关评论列表状态容器：仅依赖 [CommentSourceBackend]。 */
@Stable
class CommentUiState internal constructor(
    private val backend: CommentSourceBackend,
    private val scope: CoroutineScope,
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
    var episodeError by mutableStateOf<String?>(null)
        private set
    internal var episodeErrorKind by mutableStateOf<CommentLoadFailureKind?>(null)
        private set
    internal var episodeErrorRawDetail by mutableStateOf<String?>(null)
        private set
    var selectedLocalEpisodeId by mutableStateOf<Long?>(null)
        private set
    var episodeComments by mutableStateOf<List<CommentThread>>(emptyList())
        private set
    var sortMode by mutableStateOf(CommentSortMode.DEFAULT)
        private set
    var episodeVisibleCount by mutableIntStateOf(0)
        private set
    val sortedEpisodeComments: List<CommentThread>
        get() = sortEpisodeComments(episodeComments, sortMode)
    val visibleEpisodeComments: List<CommentThread>
        get() = sortedEpisodeComments.take(episodeVisibleCount)
    val episodeHasMore: Boolean
        get() = episodeVisibleCount < episodeComments.size
    var episodeLoading by mutableStateOf(false)
        private set
    private var activeJob: Job? = null
    private var activeRequestToken = 0L
    private var activeKey: Long? = null
    private var configuration: CommentConfiguration? = null
    private var loadedEpisodeCommentId: String? = null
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
        episodeComments = emptyList()
        loadedEpisodeCommentId = null
        episodeVisibleCount = 0
        episodeError = null
        episodeErrorKind = null
        episodeErrorRawDetail = null
        episodeIndexLoading = false
        episodeLoading = false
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
        episodeLoading = false
    }

    fun updateSortMode(mode: CommentSortMode) {
        if (sortMode == mode) return
        sortMode = mode
        episodeVisibleCount = episodeComments.size.coerceAtMost(EPISODE_COMMENT_BATCH_SIZE)
    }

    fun selectEpisode(localId: Long) {
        cancelActiveLoad()
        selectedLocalEpisodeId = localId
        episodeComments = emptyList()
        loadedEpisodeCommentId = null
        episodeVisibleCount = 0
        episodeError = null
        episodeErrorKind = null
        episodeErrorRawDetail = null
        activeKey?.let { selectedEpisodes[it] = localId }
        loadEpisodeComments()
    }

    /** 面板内手动选集纠偏：直接绑定远端分集 ID 并加载该集评论（同步配置键防旋转/`applySettings()` 重置）。 */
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
        episodeComments = emptyList()
        loadedEpisodeCommentId = null
        episodeVisibleCount = 0
        episodeError = null
        episodeErrorKind = null
        episodeErrorRawDetail = null
        loadEpisodeComments()
    }

    fun currentMappedEpisode(): CommentEpisodeRef? {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        return (mappingFor(local) as? CommentEpisodeMapping.Mapped)?.episode
    }

    fun refresh() {
        cancelActiveLoad()
        if (episodeRefs.isEmpty() || selectedLocalEpisodeId == null) loadEpisodeIndex(refresh = true)
        else loadEpisodeComments(refresh = true)
    }

    fun showMoreEpisodeComments() {
        episodeVisibleCount = (episodeVisibleCount + EPISODE_COMMENT_BATCH_SIZE)
            .coerceAtMost(episodeComments.size)
    }

    private fun activate() {
        if (subjectId.isNullOrBlank() || episodeError != null) return
        if (episodeRefs.isEmpty()) {
            loadEpisodeIndex()
        } else {
            val remoteId = selectedRemoteEpisodeId()
            if (!remoteId.isNullOrBlank() && loadedEpisodeCommentId != remoteId) loadEpisodeComments()
        }
    }

    private fun loadEpisodeIndex(refresh: Boolean = false) {
        val subject = subjectId?.takeIf { it.isNotBlank() } ?: return
        if (episodeIndexLoading) return
        episodeIndexLoading = true
        episodeError = null
        episodeErrorKind = null
        episodeErrorRawDetail = null
        val requestToken = ++activeRequestToken
        activeJob = scope.launch {
            var loadSelectedEpisode = false
            try {
                val result = runSuspendCatching { backend.resolveEpisodes(subject, refresh) }
                if (activeRequestToken != requestToken) return@launch
                result.onSuccess { refs ->
                    episodeRefs = refs
                    val currentSelection = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId }
                    if (currentSelection == null || resolveRemoteEpisodeId(currentSelection) == null) {
                        selectedLocalEpisodeId = localEpisodes.firstOrNull {
                            resolveRemoteEpisodeId(it) != null
                        }?.id
                    }
                    selectedLocalEpisodeId?.let { localId -> activeKey?.let { selectedEpisodes[it] = localId } }
                    loadSelectedEpisode = selectedLocalEpisodeId != null
                }.onFailure { throwable ->
                    val detail = throwable.message?.takeIf { it.isNotBlank() }?.take(120)
                    episodeErrorKind = CommentLoadFailureKind.EPISODE_INDEX
                    episodeErrorRawDetail = detail
                    episodeError = detail ?: "Failed to load episode index"
                }
            } finally {
                if (activeRequestToken == requestToken) {
                    episodeIndexLoading = false
                    activeJob = null
                }
            }
            if (activeRequestToken == requestToken && loadSelectedEpisode) loadEpisodeComments()
        }
    }

    private fun loadEpisodeComments(refresh: Boolean = false) {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return
        val remoteId = resolveRemoteEpisodeId(local) ?: run {
            episodeComments = emptyList()
            loadedEpisodeCommentId = null
            episodeVisibleCount = 0
            episodeError = null
            episodeErrorKind = null
            episodeErrorRawDetail = null
            episodeLoading = false
            return
        }
        if (episodeLoading) return
        episodeLoading = true
        episodeError = null
        episodeErrorKind = null
        episodeErrorRawDetail = null
        val requestToken = ++activeRequestToken
        activeJob = scope.launch {
            try {
                val result = runSuspendCatching { backend.getEpisodeComments(remoteId, refresh) }
                if (activeRequestToken != requestToken) return@launch
                result.onSuccess {
                    episodeComments = it
                    loadedEpisodeCommentId = remoteId
                    episodeVisibleCount = it.size.coerceAtMost(EPISODE_COMMENT_BATCH_SIZE)
                }.onFailure { throwable ->
                    val detail = throwable.message?.takeIf { it.isNotBlank() }?.take(120)
                    episodeErrorKind = CommentLoadFailureKind.EPISODE_COMMENTS
                    episodeErrorRawDetail = detail
                    episodeError = detail ?: "Failed to load episode comments"
                }
            } finally {
                if (activeRequestToken == requestToken) {
                    episodeLoading = false
                    activeJob = null
                }
            }
        }
    }

    private fun resolveRemoteEpisodeId(local: LocalCommentEpisode): String? =
        local.remoteEpisodeId?.takeIf { it.isNotBlank() }
            ?: (mappingFor(local) as? CommentEpisodeMapping.Mapped)?.episode?.id

    private fun selectedRemoteEpisodeId(): String? {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        return resolveRemoteEpisodeId(local)
    }

    fun mappingFor(local: LocalCommentEpisode): CommentEpisodeMapping {
        val directId = local.remoteEpisodeId?.takeIf { it.isNotBlank() }
        if (directId != null) {
            episodeRefs.firstOrNull { it.id == directId }?.let { return CommentEpisodeMapping.Mapped(it) }
        }
        return backend.mapLocalEpisode(local.number, episodeRefs, episodeOffset)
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
fun CommentAutoLoadEffect(
    state: CommentUiState,
    listState: LazyListState,
    enabled: Boolean = true,
) {
    LaunchedEffect(listState, enabled, state.episodeHasMore, state.episodeError, state.subjectId, state.selectedLocalEpisodeId) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            shouldAutoLoadComments(lastVisibleIndex, layoutInfo.totalItemsCount) &&
                state.episodeHasMore &&
                state.episodeError == null
        }.distinctUntilChanged().collect { shouldLoad ->
            if (shouldLoad) state.showMoreEpisodeComments()
        }
    }
}

@Composable
private fun EpisodeCommentRow(
    thread: CommentThread,
    imageRenderConfig: CommentImageRenderConfig,
    imageLoader: CommentImageLoader,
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
    val fallbackAuthorName = stringResource(R.string.anime_comment_anonymous_user)
    CommentRowShell(
        author = thread.author,
        authorFallbackName = fallbackAuthorName,
        time = relativeCommentTime(thread.createdAtSeconds, context),
        trailing = thread.reactionCount.takeIf { it > 0 }?.let {
            stringResource(R.string.anime_comment_likes, it)
        },
        imageLoader = imageLoader,
        isTv = isTv,
        hasInteractiveChildren = hasInteractiveChildren,
        allowCustomImageTls = imageRenderConfig.allowCustomImageTls,
        itemFocusRequester = itemFocusRequester,
        onItemFocused = onItemFocused,
    ) {
        CommentRichTextBlock(
            richText = thread.content,
            key = "episode-${thread.id}",
            imageRenderConfig = imageRenderConfig,
            imageLoader = imageLoader,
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
                            imageLoader = imageLoader,
                            allowCustomImageTls = imageRenderConfig.allowCustomImageTls,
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
                                    stringResource(R.string.anime_comment_reply_to, it),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = primaryColor,
                                )
                            }
                            CommentRichTextBlock(
                                richText = reply.content,
                                key = "reply-${reply.id}",
                                imageRenderConfig = imageRenderConfig,
                                imageLoader = imageLoader,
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
                                stringResource(R.string.anime_comment_collapse_replies)
                            } else {
                                stringResource(
                                    R.string.anime_comment_expand_replies,
                                    thread.replies.size - COLLAPSED_REPLY_COUNT,
                                )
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
    imageLoader: CommentImageLoader,
    isTv: Boolean = false,
    hasInteractiveChildren: Boolean = false,
    allowCustomImageTls: Boolean = false,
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
            imageLoader = imageLoader,
            allowCustomImageTls = allowCustomImageTls,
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
    imageLoader: CommentImageLoader,
    allowCustomImageTls: Boolean = false,
) {
    val resolvedName = author.displayName.ifBlank { authorFallbackName }
    val avatarUrl = author.avatarUrl
    val bytes by androidx.compose.runtime.produceState<ByteArray?>(initialValue = null, avatarUrl, allowCustomImageTls, imageLoader) {
        value = avatarUrl?.let { imageLoader.loadAvatar(it, allowCustomTls = allowCustomImageTls) }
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
                contentDescription = stringResource(R.string.anime_comment_avatar_cd, resolvedName),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun LazyListScope.episodeCommentItems(
    state: CommentUiState,
    providerDisplayName: String,
    imageRenderConfig: CommentImageRenderConfig,
    imageLoader: CommentImageLoader,
    isTv: Boolean,
    requesterForIndex: ((Int) -> FocusRequester)? = null,
    onItemFocused: ((Int) -> Unit)? = null,
) {
    when {
        state.episodeIndexLoading -> item(key = "comment-episode-index-loading") { CommentLoadingRow() }
        state.episodeError != null && state.episodeRefs.isEmpty() ->
            item(key = "comment-episode-index-error") { CommentErrorRow(resolveCommentErrorMessage(state), state::refresh) }
        state.episodeRefs.isEmpty() && state.episodeComments.isEmpty() && !state.episodeLoading ->
            item(key = "comment-episode-index-empty") {
                CommentEmptyRow(stringResource(R.string.anime_comment_no_episode_index_provider, providerDisplayName))
            }
        state.episodeComments.isEmpty() && state.episodeLoading ->
            item(key = "comment-episode-loading") { CommentLoadingRow() }
        state.episodeError != null ->
            item(key = "comment-episode-error") { CommentErrorRow(resolveCommentErrorMessage(state), state::refresh) }
        state.episodeComments.isEmpty() ->
            item(key = "comment-episode-empty") {
                val mapped = state.currentMappedEpisode()
                CommentEmptyRow(
                    if (mapped == null && state.episodeRefs.isNotEmpty()) {
                        stringResource(R.string.anime_comment_episode_unmapped)
                    } else {
                        stringResource(R.string.anime_comment_episode_empty)
                    },
                )
            }
        else -> {
            val visible = state.visibleEpisodeComments
            itemsIndexed(
                visible,
                key = { _, it -> "episode-comment-${it.id}" },
                contentType = { _, _ -> "episode-comment" },
            ) { idx, thread ->
                EpisodeCommentRow(
                    thread = thread,
                    imageRenderConfig = imageRenderConfig,
                    imageLoader = imageLoader,
                    isTv = isTv,
                    itemFocusRequester = requesterForIndex?.invoke(idx),
                    onItemFocused = onItemFocused?.let { cb -> { cb(idx) } },
                )
            }
            item(key = "comment-episode-more") {
                if (!state.episodeHasMore) {
                    Text(
                        stringResource(R.string.anime_comment_all_shown, state.episodeComments.size),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
fun EpisodeCommentPanel(
    state: CommentUiState,
    configured: Boolean,
    listState: LazyListState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    providerDisplayName: String,
    imageRenderConfig: CommentImageRenderConfig,
    imageLoader: CommentImageLoader,
    modifier: Modifier = Modifier,
    attributionSummary: String? = null,
    isManuallyCleared: Boolean = false,
    isDrawer: Boolean = false,
    isTv: Boolean = false,
    collapsible: Boolean = !isDrawer,
    onChangeSubject: (() -> Unit)? = null,
    onClearMatch: (() -> Unit)? = null,
    onResetAutoMatch: (() -> Unit)? = null,
    onSelectRemoteEpisode: ((CommentEpisodeRef) -> Unit)? = null,
    onCloseDrawer: (() -> Unit)? = null,
) {
    val effectiveExpanded = expanded || isDrawer || !collapsible
    val scope = rememberCoroutineScope()
    CommentAutoLoadEffect(state, listState, enabled = configured && effectiveExpanded)
    var pullRefreshRequested by remember { mutableStateOf(false) }
    var showEpisodePicker by remember { mutableStateOf(false) }
    val pullRefreshLoading = state.episodeIndexLoading || state.episodeLoading
    LaunchedEffect(pullRefreshRequested, pullRefreshLoading) {
        if (pullRefreshRequested && !pullRefreshLoading) pullRefreshRequested = false
    }

    // TV 抽屉首焦温和移交 + CH±/PgUp/PgDn 焦点同步翻页
    val itemFocusRequesters = remember(state.subjectId, state.selectedLocalEpisodeId) { mutableMapOf<Int, FocusRequester>() }
    var pendingTvFocusIndex by remember { mutableStateOf<Int?>(null) }
    var tvInitialFocusDone by remember(state.subjectId, state.selectedLocalEpisodeId) { mutableStateOf(false) }
    var userFocusedItemInList by remember(state.subjectId, state.selectedLocalEpisodeId) { mutableStateOf(false) }
    var userInteractedToolbar by remember(state.subjectId, state.selectedLocalEpisodeId) { mutableStateOf(false) }

    val selectableEpisodes = state.episodeRefs
    val mappedEpisode = state.currentMappedEpisode()

    LaunchedEffect(isTv, isDrawer, state.episodeLoading, state.visibleEpisodeComments.size) {
        if (isTv && isDrawer && !tvInitialFocusDone && !state.episodeLoading && state.visibleEpisodeComments.isNotEmpty()) {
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
        val maxIdx = (state.visibleEpisodeComments.size - 1).coerceAtLeast(0)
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

        Surface(
            modifier = modifier,
            color = bgColor,
            contentColor = fgColor,
        ) {
            Column(
                modifier = if (effectiveExpanded) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.fillMaxWidth().navigationBarsPadding()
                },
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
                            stringResource(R.string.anime_comment_panel_title),
                            style = if (isTv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                            color = fgColor,
                        )
                        attributionSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (effectiveExpanded && !isTv && onChangeSubject != null) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    subColor
                                },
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
                    if (configured && state.episodeComments.isNotEmpty()) {
                        Text(
                            stringResource(R.string.anime_comment_count_short, state.episodeComments.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = subColor,
                        )
                    }
                    if (effectiveExpanded) {
                        onChangeSubject?.let { onChange ->
                            IconButton(
                                onClick = {
                                    userInteractedToolbar = true
                                    onChange()
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = stringResource(
                                        R.string.anime_comment_cd_change_subject_provider,
                                        providerDisplayName,
                                    ),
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
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = stringResource(R.string.anime_comment_cd_refresh),
                                tint = fgColor,
                            )
                        }
                    }
                    if (isDrawer && onCloseDrawer != null) {
                        IconButton(onClick = onCloseDrawer, modifier = Modifier.tvFocusHighlight()) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.anime_comment_cd_close_drawer),
                                tint = fgColor,
                            )
                        }
                    } else if (!isDrawer && collapsible) {
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                            contentDescription = if (expanded) {
                                stringResource(R.string.anime_comment_cd_collapse)
                            } else {
                                stringResource(R.string.anime_comment_cd_expand)
                            },
                            tint = subColor,
                        )
                    }
                }

                // 常驻选集纠偏与评论排序条（全量排序后再分页）
                if (effectiveExpanded && configured && state.subjectId != null &&
                    (selectableEpisodes.isNotEmpty() || state.episodeComments.isNotEmpty())
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusGroup()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (selectableEpisodes.isNotEmpty()) {
                            val epChipLabel = formatEpisodePickerChipLabel(mappedEpisode)
                            FilledTonalButton(
                                onClick = {
                                    userInteractedToolbar = true
                                    showEpisodePicker = true
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (mappedEpisode == null) {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    contentColor = if (mappedEpisode == null) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                ),
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
                                    .tvFocusHighlight(),
                            ) {
                                Text(
                                    text = epChipLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (state.episodeComments.isNotEmpty()) {
                            CommentSortMode.entries.forEach { mode ->
                                val selected = state.sortMode == mode
                                FilledTonalButton(
                                    onClick = {
                                        userInteractedToolbar = true
                                        state.updateSortMode(mode)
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
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
                                        .tvFocusHighlight(),
                                ) {
                                    Text(
                                        text = stringResource(mode.labelRes),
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
                                    text = stringResource(R.string.anime_comment_identifying_anime),
                                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                    color = subColor,
                                )
                                onChangeSubject?.let { onChange ->
                                    TextButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                        Text(stringResource(R.string.anime_comment_manual_bind))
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
                                    val count = state.visibleEpisodeComments.size
                                    if (count <= 0) return@onPreviewKeyEvent false
                                    val step = listState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(3)
                                    when (native.keyCode) {
                                        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                                            val target = (listState.firstVisibleItemIndex - step).coerceAtLeast(0)
                                            pendingTvFocusIndex = target
                                            true
                                        }
                                        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                                            if (state.episodeHasMore && listState.firstVisibleItemIndex + step >= count - 2) {
                                                state.showMoreEpisodeComments()
                                            }
                                            val maxIdx = (state.visibleEpisodeComments.size - 1).coerceAtLeast(0)
                                            val target = (listState.firstVisibleItemIndex + step).coerceAtMost(maxIdx)
                                            pendingTvFocusIndex = target
                                            true
                                        }
                                        else -> false
                                    }
                                }
                            } else listModifier

                            LazyColumn(state = listState, modifier = pagedModifier) {
                                if (state.subjectId == null) {
                                    item(key = "episode-comments-no-link") {
                                        Column(
                                            Modifier.fillMaxWidth().padding(20.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = if (isManuallyCleared) {
                                                    stringResource(R.string.anime_comment_cleared_body)
                                                } else {
                                                    stringResource(
                                                        R.string.anime_comment_no_subject_linked_provider,
                                                        providerDisplayName,
                                                    )
                                                },
                                                style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                                color = subColor,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.focusGroup(),
                                            ) {
                                                onChangeSubject?.let { onChange ->
                                                    FilledTonalButton(
                                                        onClick = onChange,
                                                        modifier = Modifier.tvFocusHighlight(),
                                                    ) {
                                                        Text(stringResource(R.string.anime_comment_search_and_bind))
                                                    }
                                                }
                                                if (isManuallyCleared) {
                                                    onResetAutoMatch?.let { onReset ->
                                                        OutlinedButton(
                                                            onClick = onReset,
                                                            modifier = Modifier.tvFocusHighlight(),
                                                        ) {
                                                            Text(stringResource(R.string.anime_comment_reset_auto_action))
                                                        }
                                                    }
                                                } else {
                                                    onClearMatch?.let { onClear ->
                                                        OutlinedButton(
                                                            onClick = onClear,
                                                            modifier = Modifier.tvFocusHighlight(),
                                                        ) {
                                                            Text(stringResource(R.string.anime_comment_clear_action))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    episodeCommentItems(
                                        state = state,
                                        providerDisplayName = providerDisplayName,
                                        imageRenderConfig = imageRenderConfig,
                                        imageLoader = imageLoader,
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
        UvUPlayerOverlayTheme(isTv = false) {
            renderPanelBody()
        }
    } else {
        renderPanelBody()
    }

    if (showEpisodePicker && selectableEpisodes.isNotEmpty()) {
        CommentEpisodePickerDialog(
            providerDisplayName = providerDisplayName,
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
}

@Composable
private fun CommentEpisodePickerDialog(
    providerDisplayName: String,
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
    val pickerListState = rememberLazyListState(
        initialFirstVisibleItemIndex = (selectedIdx - 1).coerceAtLeast(0),
    )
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
                    stringResource(R.string.anime_comment_pick_episode_title_provider, providerDisplayName),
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
                                Text(
                                    text = "[SP]",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                )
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
                                    text = stringResource(R.string.anime_comment_count_short, ep.commentCount),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.anime_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun resolveCommentErrorMessage(state: CommentUiState): String =
    state.episodeErrorRawDetail ?: when (state.episodeErrorKind) {
        CommentLoadFailureKind.EPISODE_INDEX -> stringResource(R.string.anime_comment_load_index_failed)
        CommentLoadFailureKind.EPISODE_COMMENTS -> stringResource(R.string.anime_comment_load_episode_failed)
        null -> state.episodeError.orEmpty()
    }

private fun formatEpisodeSortNumber(sort: Double): String {
    val intVal = sort.toInt()
    return if (abs(sort - intVal) < 1e-6) intVal.toString() else sort.toString()
}

@Composable
private fun formatEpisodePickerChipLabel(ep: CommentEpisodeRef?): String {
    if (ep == null) return stringResource(R.string.anime_comment_ep_chip_unmatched)
    val num = formatEpisodeSortNumber(ep.sort)
    return if (ep.isSpecial) {
        stringResource(R.string.anime_comment_ep_chip_sp, num)
    } else {
        stringResource(R.string.anime_comment_ep_chip_normal, num)
    }
}

@Composable
private fun formatEpisodeRowLabel(ep: CommentEpisodeRef): String {
    val num = formatEpisodeSortNumber(ep.sort)
    val prefix = if (ep.isSpecial) "SP $num" else stringResource(R.string.anime_comment_ep_row_normal, num)
    return if (ep.title.isNotBlank()) "$prefix  ${ep.title}" else prefix
}

internal fun relativeCommentTime(seconds: Long, context: Context? = null): String {
    if (seconds <= 0) {
        return context?.localizedStringOrFallback(R.string.anime_time_unknown, "Unknown time") ?: "Unknown time"
    }
    val delta = (System.currentTimeMillis() / 1000 - seconds).coerceAtLeast(0)
    return when {
        delta < 60 -> context?.localizedStringOrFallback(R.string.anime_time_just_now, "Just now") ?: "Just now"
        delta < 3600 -> {
            val mins = delta / 60
            context?.localizedStringOrFallback(R.string.anime_time_minutes_ago, "${mins}m ago", mins) ?: "${mins}m ago"
        }
        delta < 86_400 -> {
            val hours = delta / 3600
            context?.localizedStringOrFallback(R.string.anime_time_hours_ago, "${hours}h ago", hours) ?: "${hours}h ago"
        }
        delta < 259_200 -> {
            val days = delta / 86_400
            context?.localizedStringOrFallback(R.string.anime_time_days_ago, "${days}d ago", days) ?: "${days}d ago"
        }
        else -> formatLogDate(seconds * 1000)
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
    Row(
        Modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = retry, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.anime_retry))
        }
    }
}

@Composable
internal fun CommentEmptyRow(message: String) {
    Text(
        message,
        Modifier.fillMaxWidth().padding(24.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal fun shouldAutoLoadComments(lastVisibleIndex: Int, totalItemsCount: Int): Boolean =
    lastVisibleIndex >= 0 &&
        totalItemsCount > 0 &&
        lastVisibleIndex >= totalItemsCount - COMMENT_AUTO_LOAD_THRESHOLD

internal fun commentThreadHasInteractiveChildren(
    thread: CommentThread,
    visibleReplies: List<CommentReply> = thread.replies.take(COLLAPSED_REPLY_COUNT),
    maxCollapsedChars: Int = 200,
): Boolean {
    if (thread.replies.size > COLLAPSED_REPLY_COUNT) return true
    if (richTextHasInteractiveElement(thread.content, maxCollapsedChars)) return true
    return visibleReplies.any { reply -> richTextHasInteractiveElement(reply.content, maxCollapsedChars) }
}

internal fun richTextHasInteractiveElement(
    richText: CommentRichText,
    maxCollapsedChars: Int = 200,
): Boolean {
    if (richTextPlainLength(richText.nodes) > maxCollapsedChars) return true
    if (containsSpoiler(richText.nodes)) return true
    return splitRichTextSegments(richText.nodes).any { it is RichTextSegment.ImagePart }
}

private const val COLLAPSED_REPLY_COUNT = 3
private const val COMMENT_AUTO_LOAD_THRESHOLD = 4
internal const val EPISODE_COMMENT_BATCH_SIZE = 20
