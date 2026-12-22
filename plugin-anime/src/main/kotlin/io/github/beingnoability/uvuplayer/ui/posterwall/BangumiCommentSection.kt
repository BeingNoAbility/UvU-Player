package io.github.beingnoability.uvuplayer.ui.posterwall

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentAuthor
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeMapping
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.bangumi.comment.mapBangumiEpisode
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatLogDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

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
    var episodeVisibleCount by mutableIntStateOf(0)
        private set
    val visibleEpisodeComments: List<BangumiEpisodeCommentThread>
        get() = episodeComments.take(episodeVisibleCount)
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
    content: @Composable () -> Unit,
) {
    val primaryText = MaterialTheme.colorScheme.onSurface
    val secondaryText = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            // 外层容器使用 focusGroup + tvFocusHighlight 显示整条评论焦点框；
            // 仅在无展开/剧透/图片等可交互子按钮的纯文本评论上保留可聚焦目标，
            // 避免带交互按钮的评论多出一层无效作者栏焦点停顿，同时确保 TV 端仍能顺畅 D-Pad 浏览纯文本评论。
            .then(if (isTv) Modifier.focusGroup().tvFocusHighlight() else Modifier)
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
            item(key = "bangumi-episode-empty") { CommentEmptyRow("这一集暂时没有评论") }
        else -> {
            items(
                state.visibleEpisodeComments,
                key = { "episode-comment-${it.id}" },
                contentType = { "bangumi-episode-comment" },
            ) { thread ->
                BangumiEpisodeCommentRow(thread, emojiBaseUrl, allowedImageHosts, allowCustomImageTls, isTv = isTv)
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
    onCloseDrawer: (() -> Unit)? = null,
) {
    val effectiveExpanded = expanded || isDrawer || !collapsible
    BangumiCommentAutoLoadEffect(state, listState, enabled = configured && effectiveExpanded)
    var pullRefreshRequested by remember { mutableStateOf(false) }
    val pullRefreshLoading = state.episodeIndexLoading || state.episodeLoading
    LaunchedEffect(pullRefreshRequested, pullRefreshLoading) {
        if (pullRefreshRequested && !pullRefreshLoading) pullRefreshRequested = false
    }
    val isCollapsedDock = !isDrawer && collapsible && !effectiveExpanded
    val renderPanelBody: @Composable () -> Unit = {
        // 统一消费 MaterialTheme 语义色：折叠态走暗色影院底栏，展开态竖屏跟随宿主主题，全屏/TV 抽屉继承暗色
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
                            vertical = if (isCollapsedDock) 10.dp else 12.dp,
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
                            IconButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                                Icon(Icons.Filled.Edit, contentDescription = "更换 Bangumi 条目", tint = fgColor)
                            }
                        }
                        IconButton(
                            onClick = { if (state.subjectId != null) state.refresh() },
                            enabled = state.subjectId != null && !pullRefreshLoading,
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
                        // 底部停靠栏方向：展开态显示向下收起箭头，折叠态显示向上展开箭头
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                            contentDescription = if (expanded) "收起本集评论" else "展开本集评论",
                            tint = subColor,
                        )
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
                            LazyColumn(state = listState, modifier = listModifier) {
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
                                    )
                                }
                            }
                        }
                        // Android TV 无触摸下拉刷新（且顶栏已有刷新按钮），未关联条目亦无需下拉刷新；
                        // 跳过 PullToRefreshBox 彻底避免 Material3 Indicator 刷新圆标遮挡抽屉首项按钮。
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
