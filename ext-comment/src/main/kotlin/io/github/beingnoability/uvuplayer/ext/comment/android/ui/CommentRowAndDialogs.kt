package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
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
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentAuthor
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ext.comment.android.SafeCommentImagePipeline
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

internal data class CommentMediaContext(
    val sourceId: String,
    val mediaPolicy: CommentMediaPolicy,
    val imagePipeline: SafeCommentImagePipeline,
    val publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    val isTv: Boolean = false,
)

internal data class CommentRowFocusConfig(
    val hasInteractiveChildren: Boolean = false,
    val itemFocusRequester: FocusRequester? = null,
    val onItemFocused: (() -> Unit)? = null,
)

internal data class CommentListItemsConfig(
    val sourceDisplayName: String,
    val media: CommentMediaContext,
    val requesterForIndex: ((Int) -> FocusRequester)? = null,
    val onItemFocused: ((Int) -> Unit)? = null,
)

@Composable
internal fun CommentThreadRow(
    thread: CommentThread,
    media: CommentMediaContext,
    focus: CommentRowFocusConfig = CommentRowFocusConfig(),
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
        media = media,
        focus = focus.copy(hasInteractiveChildren = hasInteractiveChildren),
    ) {
        CommentRichTextBlock(
            richText = thread.content,
            key = "thread-${thread.id}",
            sourceId = media.sourceId,
            mediaPolicy = media.mediaPolicy,
            imagePipeline = media.imagePipeline,
            publishImage = media.publishImage,
            isTv = media.isTv,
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
                            size = if (media.isTv) 32.dp else 28.dp,
                            media = media,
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
                                    style = if (media.isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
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
                                sourceId = media.sourceId,
                                mediaPolicy = media.mediaPolicy,
                                imagePipeline = media.imagePipeline,
                                publishImage = media.publishImage,
                                small = true,
                                isTv = media.isTv,
                            )
                        }
                    }
                }
                if (thread.replies.size > COLLAPSED_REPLY_COUNT) {
                    TextButton(onClick = { repliesExpanded = !repliesExpanded }, modifier = Modifier.tvFocusHighlight()) {
                        Text(
                            if (repliesExpanded) {
                                stringResource(R.string.cm_collapse_replies)
                            } else {
                                val hiddenCount = thread.replies.size - COLLAPSED_REPLY_COUNT
                                pluralStringResource(R.plurals.cm_expand_replies, hiddenCount, hiddenCount)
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
    media: CommentMediaContext,
    focus: CommentRowFocusConfig = CommentRowFocusConfig(),
    content: @Composable () -> Unit,
) {
    val primaryText = MaterialTheme.colorScheme.onSurface
    val secondaryText = MaterialTheme.colorScheme.onSurfaceVariant
    val resolvedName = author.displayName.ifBlank { authorFallbackName }
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (media.isTv) {
                    Modifier
                        .focusGroup()
                        .then(if (focus.itemFocusRequester != null) Modifier.focusRequester(focus.itemFocusRequester) else Modifier)
                        .then(if (focus.onItemFocused != null) Modifier.onFocusChanged { if (it.hasFocus) focus.onItemFocused.invoke() } else Modifier)
                        .tvFocusHighlight()
                } else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CommentAvatar(
            author = author,
            authorFallbackName = authorFallbackName,
            size = if (media.isTv) 44.dp else 40.dp,
            media = media,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (media.isTv && !focus.hasInteractiveChildren) Modifier.focusable() else Modifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    resolvedName,
                    modifier = Modifier.weight(1f),
                    style = if (media.isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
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
    media: CommentMediaContext,
) {
    val resolvedName = author.displayName.ifBlank { authorFallbackName }
    val avatarUrl = author.avatarUrl
    val bytes by produceState<ByteArray?>(initialValue = null, avatarUrl, media.sourceId, media.mediaPolicy, media.imagePipeline) {
        value = avatarUrl?.let { media.imagePipeline.loadAvatar(media.sourceId, it, media.mediaPolicy) }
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

internal fun LazyListScope.commentItems(
    state: CommentUiState,
    config: CommentListItemsConfig,
) {
    when {
        state.episodeIndexLoading -> item(key = "cm-index-loading") { CommentLoadingRow() }
        state.loadError != null && !state.isSubjectLevelMode && state.episodeRefs.isEmpty() ->
            item(key = "cm-index-error") { CommentErrorRow(resolveCommentErrorMessage(state), state::refresh) }
        !state.isSubjectLevelMode && state.episodeRefs.isEmpty() && state.comments.isEmpty() && !state.commentsLoading ->
            item(key = "cm-index-empty") { CommentEmptyRow(stringResource(R.string.cm_no_episode_index, config.sourceDisplayName)) }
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
                    media = config.media.copy(sourceId = state.source.sourceId),
                    focus = CommentRowFocusConfig(
                        itemFocusRequester = config.requesterForIndex?.invoke(idx),
                        onItemFocused = config.onItemFocused?.let { cb -> { cb(idx) } },
                    ),
                )
            }
            item(key = "cm-footer") {
                CommentListFooter(state)
            }
        }
    }
}

@Composable
private fun CommentListFooter(state: CommentUiState) {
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
                pluralStringResource(R.plurals.cm_all_shown, state.comments.size, state.comments.size),
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun CommentSourcePickerDialog(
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
internal fun CommentEpisodePickerDialog(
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
                                    text = pluralStringResource(R.plurals.cm_count_short, ep.commentCount, ep.commentCount),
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
internal fun resolveCommentErrorMessage(state: CommentUiState): String {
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
internal fun formatEpisodePickerChipLabel(ep: CommentEpisodeRef?): String {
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

@Composable
internal fun formatCommentAttributionSummary(result: CommentAttributionResult?): String? {
    if (result == null) return null
    if (result.isExplicitlyEmpty) return stringResource(R.string.cm_cleared_summary)
    if (result.isLowConfidence && result.subjectId.isNullOrBlank()) {
        return if (result.candidates.isNotEmpty()) stringResource(R.string.cm_low_confidence_summary) else null
    }
    val base = result.subjectTitle?.takeIf { it.isNotBlank() } ?: return null
    val epText = result.episodeSort?.let {
        val formatted = if (it % 1.0 == 0.0) it.toLong().toString() else it.toString()
        stringResource(R.string.cm_episode_number_short, formatted)
    }
    val core = listOfNotNull(base, epText).joinToString(" · ")
    return if (result.conflict) stringResource(R.string.cm_attribution_conflict, core) else core
}
