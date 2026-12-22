package io.github.beingnoability.uvuplayer.ui.posterwall

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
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
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentAuthor
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeMapping
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.bangumi.comment.mapBangumiEpisode
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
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

enum class CommentSortMode(val label: String) {
    DEFAULT("默认"),
    HOT("最热"),
    LATEST("最新"),
}

internal fun sortEpisodeComments(
    comments: List<BangumiEpisodeCommentThread>,
    mode: CommentSortMode,
): List<BangumiEpisodeCommentThread> = when (mode) {
    CommentSortMode.DEFAULT -> comments
    CommentSortMode.HOT -> comments.sortedWith(
        compareByDescending<BangumiEpisodeCommentThread> { it.reactionCount }
            .thenByDescending { it.replies.size }
            .thenByDescending { it.createdAtSeconds },
    )
    CommentSortMode.LATEST -> comments.sortedByDescending { it.createdAtSeconds }
}

data class LocalCommentEpisode(
    val id: Long,
    val number: Long,
    val title: String?,
    val remoteEpisodeId: Long? = null,
)

@Stable
class BangumiCommentUiState internal constructor(
    private val provider: BangumiCommentProviderContract,
    private val scope: CoroutineScope,
) {
    var subjectId by mutableStateOf<Long?>(null)
        private set
    var localEpisodes by mutableStateOf<List<LocalCommentEpisode>>(emptyList())
        private set
    var bangumiEpisodeOffset by mutableLongStateOf(0L)
        private set
    var episodeRefs by mutableStateOf<List<BangumiEpisodeRef>>(emptyList())
        private set
    var episodeIndexLoading by mutableStateOf(false)
        private set
    var episodeError by mutableStateOf<String?>(null)
        private set
    var selectedLocalEpisodeId by mutableStateOf<Long?>(null)
        private set
    var episodeComments by mutableStateOf<List<BangumiEpisodeCommentThread>>(emptyList())
        private set
    var sortMode by mutableStateOf(CommentSortMode.DEFAULT)
        private set
    var episodeVisibleCount by mutableIntStateOf(0)
        private set
    val sortedEpisodeComments: List<BangumiEpisodeCommentThread>
        get() = sortEpisodeComments(episodeComments, sortMode)
    val visibleEpisodeComments: List<BangumiEpisodeCommentThread>
        get() = sortedEpisodeComments.take(episodeVisibleCount)
    val episodeHasMore: Boolean
        get() = episodeVisibleCount < episodeComments.size
    var episodeLoading by mutableStateOf(false)
        private set
    private var activeJob: Job? = null
    private var activeRequestToken = 0L
    private var activeKey: Long? = null
    private var configuration: CommentConfiguration? = null
    private var loadedEpisodeCommentId: Long? = null
    private val selectedEpisodes = mutableMapOf<Long, Long>()

    fun configure(
        key: Long,
        subject: Long?,
        episodes: List<LocalCommentEpisode>,
        active: Boolean,
        preferredEpisodeId: Long? = null,
        bangumiEpisodeOffset: Long = 0L,
    ) {
        val nextConfiguration = CommentConfiguration(
            key = key.takeIf { it > 0 },
            subject = subject,
            episodes = episodes,
            preferredEpisodeId = preferredEpisodeId,
            bangumiEpisodeOffset = bangumiEpisodeOffset,
        )
        if (configuration == nextConfiguration) {
            if (active) activate() else deactivate()
            return
        }
        cancelActiveLoad()
        configuration = nextConfiguration
        activeKey = nextConfiguration.key
        subjectId = subject
        localEpisodes = episodes
        this.bangumiEpisodeOffset = nextConfiguration.bangumiEpisodeOffset
        selectedLocalEpisodeId = preferredEpisodeId ?: activeKey?.let(selectedEpisodes::get)
        episodeRefs = emptyList()
        episodeComments = emptyList()
        loadedEpisodeCommentId = null
        episodeVisibleCount = 0
        episodeError = null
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
        activeKey?.let { selectedEpisodes[it] = localId }
        loadEpisodeComments()
    }

    /** 面板内手动选集纠偏：直接绑定远端 Bangumi 分集 ID 并加载该集评论（同步配置键防旋转/`applySettings()` 重置）。 */
    fun selectRemoteEpisode(ref: BangumiEpisodeRef) {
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
            bangumiEpisodeOffset = bangumiEpisodeOffset,
        )
        episodeComments = emptyList()
        loadedEpisodeCommentId = null
        episodeVisibleCount = 0
        episodeError = null
        loadEpisodeComments()
    }

    fun currentMappedEpisode(): BangumiEpisodeRef? {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        return (mappingFor(local) as? BangumiEpisodeMapping.Mapped)?.episode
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
        if (subjectId == null || episodeError != null) return
        if (episodeRefs.isEmpty()) {
            loadEpisodeIndex()
        } else {
            val remoteId = selectedRemoteEpisodeId()
            if (remoteId != null && loadedEpisodeCommentId != remoteId) loadEpisodeComments()
        }
    }

    private fun loadEpisodeIndex(refresh: Boolean = false) {
        val subject = subjectId ?: return
        if (episodeIndexLoading) return
        episodeIndexLoading = true
        episodeError = null
        val requestToken = ++activeRequestToken
        activeJob = scope.launch {
            var loadSelectedEpisode = false
            try {
                val result = runSuspendCatching { provider.resolveEpisodes(subject, refresh) }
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
                    episodeError = throwable.message?.take(120) ?: "加载集数索引失败"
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
            episodeLoading = false
            return
        }
        if (episodeLoading) return
        episodeLoading = true
        episodeError = null
        val requestToken = ++activeRequestToken
        activeJob = scope.launch {
            try {
                val result = runSuspendCatching { provider.getEpisodeComments(remoteId, refresh) }
                if (activeRequestToken != requestToken) return@launch
                result.onSuccess {
                    episodeComments = it
                    loadedEpisodeCommentId = remoteId
                    episodeVisibleCount = it.size.coerceAtMost(EPISODE_COMMENT_BATCH_SIZE)
                }.onFailure { throwable ->
                    episodeError = throwable.message?.take(120) ?: "加载单集评论失败"
                }
            } finally {
                if (activeRequestToken == requestToken) {
                    episodeLoading = false
                    activeJob = null
                }
            }
        }
    }

    private fun resolveRemoteEpisodeId(local: LocalCommentEpisode): Long? =
        local.remoteEpisodeId?.takeIf { it > 0L }
            ?: (mappingFor(local) as? BangumiEpisodeMapping.Mapped)?.episode?.id

    private fun selectedRemoteEpisodeId(): Long? {
        val local = localEpisodes.firstOrNull { it.id == selectedLocalEpisodeId } ?: return null
        return resolveRemoteEpisodeId(local)
    }

    fun mappingFor(local: LocalCommentEpisode): BangumiEpisodeMapping {
        val directId = local.remoteEpisodeId?.takeIf { it > 0L }
        if (directId != null) {
            episodeRefs.firstOrNull { it.id == directId }?.let { return BangumiEpisodeMapping.Mapped(it) }
        }
        return mapBangumiEpisode(local.number, episodeRefs, bangumiEpisodeOffset)
    }

    private data class CommentConfiguration(
        val key: Long?,
        val subject: Long?,
        val episodes: List<LocalCommentEpisode>,
        val preferredEpisodeId: Long?,
        val bangumiEpisodeOffset: Long = 0L,
    )
}

@Composable
fun BangumiCommentAutoLoadEffect(
    state: BangumiCommentUiState,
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
private fun BangumiEpisodeCommentRow(
    thread: BangumiEpisodeCommentThread,
    emojiBaseUrl: String,
    allowedImageHosts: Set<String>,
    allowCustomImageTls: Boolean,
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
    CommentRowShell(
        author = thread.author,
        time = relativeBangumiTime(thread.createdAtSeconds),
        trailing = thread.reactionCount.takeIf { it > 0 }?.let { "赞 $it" },
        isTv = isTv,
        hasInteractiveChildren = hasInteractiveChildren,
        allowCustomImageTls = allowCustomImageTls,
        itemFocusRequester = itemFocusRequester,
        onItemFocused = onItemFocused,
    ) {
        BangumiRichTextText(
            thread.content,
            "episode-${thread.id}",
            isTv = isTv,
            emojiBaseUrl = emojiBaseUrl,
            allowedImageHosts = allowedImageHosts,
            allowCustomImageTls = allowCustomImageTls,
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BangumiAvatar(reply.author, if (isTv) 32.dp else 28.dp, allowCustomImageTls = allowCustomImageTls)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    reply.author.displayName,
                                    modifier = Modifier.weight(1f),
                                    style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    relativeBangumiTime(reply.createdAtSeconds),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = subColor,
                                )
                            }
                            reply.replyToAuthorName?.let {
                                Text("回复 @$it", style = MaterialTheme.typography.labelSmall, color = primaryColor)
                            }
                            BangumiRichTextText(
                                reply.content,
                                "reply-${reply.id}",
                                small = true,
                                isTv = isTv,
                                emojiBaseUrl = emojiBaseUrl,
                                allowedImageHosts = allowedImageHosts,
                                allowCustomImageTls = allowCustomImageTls,
                            )
                        }
                    }
                }
                if (thread.replies.size > COLLAPSED_REPLY_COUNT) {
                    TextButton(
                        onClick = { repliesExpanded = !repliesExpanded },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(if (repliesExpanded) "收起回复" else "展开 ${thread.replies.size - COLLAPSED_REPLY_COUNT} 条回复")
                    }
                }
            }
        }
    }
}

@Composable
internal fun CommentRowShell(
    author: BangumiCommentAuthor,
    time: String,
    trailing: String?,
    isTv: Boolean = false,
    hasInteractiveChildren: Boolean = false,
    allowCustomImageTls: Boolean = false,
    itemFocusRequester: FocusRequester? = null,
    onItemFocused: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val primaryText = MaterialTheme.colorScheme.onSurface
    val secondaryText = MaterialTheme.colorScheme.onSurfaceVariant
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
        BangumiAvatar(author, if (isTv) 44.dp else 40.dp, allowCustomImageTls = allowCustomImageTls)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (isTv && !hasInteractiveChildren) Modifier.focusable() else Modifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    author.displayName,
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
internal fun BangumiAvatar(
    author: BangumiCommentAuthor,
    size: Dp,
    allowCustomImageTls: Boolean = false,
) {
    val avatarUrl = author.avatarUrl
    val bytes by androidx.compose.runtime.produceState<ByteArray?>(initialValue = null, avatarUrl, allowCustomImageTls) {
        value = avatarUrl?.let {
            runSuspendCatching { BangumiImagePools.avatar.load(it, allowCustomTls = allowCustomImageTls) }.getOrNull()
        }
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
            author.displayName.firstOrNull()?.toString() ?: "?",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = "${author.displayName}的头像",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun LazyListScope.bangumiEpisodeCommentItems(
    state: BangumiCommentUiState,
    emojiBaseUrl: String,
    allowedImageHosts: Set<String>,
    allowCustomImageTls: Boolean,
    isTv: Boolean,
    requesterForIndex: ((Int) -> FocusRequester)? = null,
    onItemFocused: ((Int) -> Unit)? = null,
) {
    when {
        state.episodeIndexLoading -> item(key = "bangumi-episode-index-loading") { CommentLoadingRow() }
        state.episodeError != null && state.episodeRefs.isEmpty() ->
            item(key = "bangumi-episode-index-error") { CommentErrorRow(state.episodeError!!, state::refresh) }
        state.episodeRefs.isEmpty() && state.episodeComments.isEmpty() && !state.episodeLoading ->
            item(key = "bangumi-episode-index-empty") { CommentEmptyRow("Bangumi 没有可用的集数索引") }
        state.episodeComments.isEmpty() && state.episodeLoading ->
            item(key = "bangumi-episode-loading") { CommentLoadingRow() }
        state.episodeError != null ->
            item(key = "bangumi-episode-error") { CommentErrorRow(state.episodeError!!, state::refresh) }
        state.episodeComments.isEmpty() ->
            item(key = "bangumi-episode-empty") {
                val mapped = state.currentMappedEpisode()
                CommentEmptyRow(if (mapped == null && state.episodeRefs.isNotEmpty()) "未能自动定位该集，请点上方「选集」手动指定分集" else "这一集暂时没有评论")
            }
        else -> {
            val visible = state.visibleEpisodeComments
            itemsIndexed(
                visible,
                key = { _, it -> "episode-comment-${it.id}" },
                contentType = { _, _ -> "bangumi-episode-comment" },
            ) { idx, thread ->
                BangumiEpisodeCommentRow(
                    thread = thread,
                    emojiBaseUrl = emojiBaseUrl,
                    allowedImageHosts = allowedImageHosts,
                    allowCustomImageTls = allowCustomImageTls,
                    isTv = isTv,
                    itemFocusRequester = requesterForIndex?.invoke(idx),
                    onItemFocused = onItemFocused?.let { cb -> { cb(idx) } },
                )
            }
            item(key = "bangumi-episode-more") {
                if (!state.episodeHasMore) {
                    Text(
                        "已显示全部 ${state.episodeComments.size} 条评论",
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun BangumiEpisodeCommentPanel(
    state: BangumiCommentUiState,
    configured: Boolean,
    listState: LazyListState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    emojiBaseUrl: String = "https://lain.bgm.tv",
    allowedImageHosts: Set<String> = setOf("lain.bgm.tv"),
    allowCustomImageTls: Boolean = false,
    attributionSummary: String? = null,
    isDrawer: Boolean = false,
    isTv: Boolean = false,
    collapsible: Boolean = !isDrawer,
    onChangeBangumiSubject: (() -> Unit)? = null,
    onSelectRemoteEpisode: ((BangumiEpisodeRef) -> Unit)? = null,
    onCloseDrawer: (() -> Unit)? = null,
) {
    val effectiveExpanded = expanded || isDrawer || !collapsible
    val scope = rememberCoroutineScope()
    BangumiCommentAutoLoadEffect(state, listState, enabled = configured && effectiveExpanded)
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

    val selectableEpisodes = remember(state.episodeRefs) {
        state.episodeRefs.filter { it.type == 0 || it.type == 1 }
    }
    val mappedEpisode = state.currentMappedEpisode()

    LaunchedEffect(isTv, isDrawer, state.episodeLoading, state.visibleEpisodeComments.size) {
        if (isTv && isDrawer && !tvInitialFocusDone && !state.episodeLoading && state.visibleEpisodeComments.isNotEmpty()) {
            tvInitialFocusDone = true
            withFrameNanos { }
            withFrameNanos { }
            // 仅在用户尚未主动将焦点移至列表或操作栏时温和落焦至首条评论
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
                        .padding(
                            horizontal = 16.dp,
                            vertical = if (isCollapsedDock) 10.dp else 10.dp,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "本集评论",
                            style = if (isTv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                            color = fgColor,
                        )
                        attributionSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = subColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (configured && state.episodeComments.isNotEmpty()) {
                        Text(
                            "${state.episodeComments.size} 条",
                            style = MaterialTheme.typography.labelMedium,
                            color = subColor,
                        )
                    }
                    if (effectiveExpanded) {
                        onChangeBangumiSubject?.let { onChange ->
                            IconButton(
                                onClick = {
                                    userInteractedToolbar = true
                                    onChange()
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(Icons.Filled.Edit, contentDescription = "更换 Bangumi 条目", tint = fgColor)
                            }
                        }
                        IconButton(
                            onClick = {
                                userInteractedToolbar = true
                                if (state.subjectId != null && !pullRefreshLoading) state.refresh()
                            },
                            // TV 端保持 enabled=true 防止刷新开始瞬间焦点被迫逃逸出抽屉
                            enabled = isTv || (state.subjectId != null && !pullRefreshLoading),
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新评论", tint = fgColor)
                        }
                    }
                    if (isDrawer && onCloseDrawer != null) {
                        IconButton(onClick = onCloseDrawer, modifier = Modifier.tvFocusHighlight()) {
                            Icon(Icons.Filled.Close, contentDescription = "关闭评论抽屉", tint = fgColor)
                        }
                    } else if (!isDrawer && collapsible) {
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                            contentDescription = if (expanded) "收起本集评论" else "展开本集评论",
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
                                        text = mode.label,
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
                                    text = "正在识别番剧信息…",
                                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                    color = subColor,
                                )
                                onChangeBangumiSubject?.let { onChange ->
                                    TextButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                        Text("手动绑定")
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
                                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                "尚未识别或关联到 Bangumi 条目",
                                                style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                                color = subColor,
                                            )
                                            onChangeBangumiSubject?.let { onChange ->
                                                TextButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                                    Text("手动搜索并绑定 Bangumi 条目")
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    bangumiEpisodeCommentItems(
                                        state = state,
                                        emojiBaseUrl = emojiBaseUrl,
                                        allowedImageHosts = allowedImageHosts,
                                        allowCustomImageTls = allowCustomImageTls,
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
        BangumiEpisodePickerDialog(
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
private fun BangumiEpisodePickerDialog(
    episodes: List<BangumiEpisodeRef>,
    currentEpisodeId: Long?,
    onSelect: (BangumiEpisodeRef) -> Unit,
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
                Text("选择 Bangumi 分集评论", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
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
                            if (ep.type == 1) {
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
                                    text = "${ep.commentCount} 条",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) { Text("关闭") }
                }
            }
        }
    }
}

private fun formatEpisodeSortNumber(sort: Double): String {
    val intVal = sort.toInt()
    return if (abs(sort - intVal) < 1e-6) intVal.toString() else sort.toString()
}

private fun formatEpisodePickerChipLabel(ep: BangumiEpisodeRef?): String {
    if (ep == null) return "未匹配 · 选集 ▾"
    val num = formatEpisodeSortNumber(ep.sort)
    return if (ep.type == 1) "[SP] $num ▾" else "第 $num 话 ▾"
}

private fun formatEpisodeRowLabel(ep: BangumiEpisodeRef): String {
    val num = formatEpisodeSortNumber(ep.sort)
    val prefix = if (ep.type == 1) "SP $num" else "第 $num 话"
    return if (ep.title.isNotBlank()) "$prefix  ${ep.title}" else prefix
}

internal fun relativeBangumiTime(seconds: Long): String {
    if (seconds <= 0) return "时间未知"
    val delta = (System.currentTimeMillis() / 1000 - seconds).coerceAtLeast(0)
    return when {
        delta < 60 -> "刚刚"
        delta < 3600 -> "${delta / 60} 分钟前"
        delta < 86_400 -> "${delta / 3600} 小时前"
        delta < 259_200 -> "${delta / 86_400} 天前"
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
        TextButton(onClick = retry, modifier = Modifier.tvFocusHighlight()) { Text("重试") }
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
    thread: BangumiEpisodeCommentThread,
    visibleReplies: List<io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentReply> = thread.replies.take(COLLAPSED_REPLY_COUNT),
    maxCollapsedChars: Int = 200,
): Boolean {
    if (thread.replies.size > COLLAPSED_REPLY_COUNT) return true
    if (richTextHasInteractiveElement(thread.content, maxCollapsedChars)) return true
    return visibleReplies.any { reply -> richTextHasInteractiveElement(reply.content, maxCollapsedChars) }
}

internal fun richTextHasInteractiveElement(
    richText: io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichText,
    maxCollapsedChars: Int = 200,
): Boolean {
    if (richTextPlainLength(richText.nodes) > maxCollapsedChars) return true
    if (containsSpoiler(richText.nodes)) return true
    return splitRichTextSegments(richText.nodes).any { it is RichTextSegment.ImagePart }
}

private const val COLLAPSED_REPLY_COUNT = 3
private const val COMMENT_AUTO_LOAD_THRESHOLD = 4
internal const val EPISODE_COMMENT_BATCH_SIZE = 20
