package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal data class CommentPanelState(
    val uiState: CommentUiState,
    val configured: Boolean,
    val expanded: Boolean,
    val sourceDisplayName: String,
    val enabledSources: List<Pair<String, String>>,
    val activeSourceId: String,
    val media: CommentMediaContext,
    val attributionSummary: String? = null,
    val isManuallyCleared: Boolean = false,
    val isLowConfidence: Boolean = false,
    val attributionTimedOut: Boolean = false,
    val suggestedCandidates: List<CommentSubjectCandidate> = emptyList(),
    val isDrawer: Boolean = false,
    val isTv: Boolean = false,
    val collapsible: Boolean = !isDrawer,
)

internal data class CommentPanelCallbacks(
    val onExpandedChange: (Boolean) -> Unit = {},
    val onSwitchSource: (String) -> Unit,
    val onSelectSuggestedCandidate: ((CommentSubjectCandidate) -> Unit)? = null,
    val onChangeSubject: (() -> Unit)? = null,
    val onClearMatch: (() -> Unit)? = null,
    val onResetAutoMatch: (() -> Unit)? = null,
    val onRetryAttribution: (() -> Unit)? = null,
    val onSelectRemoteEpisode: ((CommentEpisodeRef) -> Unit)? = null,
    val onCloseDrawer: (() -> Unit)? = null,
)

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
internal fun EpisodeCommentPanel(
    panelState: CommentPanelState,
    callbacks: CommentPanelCallbacks,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val state = panelState.uiState
    val effectiveExpanded = panelState.expanded || panelState.isDrawer || !panelState.collapsible
    val scope = rememberCoroutineScope()
    CommentAutoLoadEffect(state, listState, enabled = panelState.configured && effectiveExpanded)
    var pullRefreshRequested by remember { mutableStateOf(false) }
    var showEpisodePicker by remember { mutableStateOf(false) }
    var showSourcePicker by remember { mutableStateOf(false) }
    val pullRefreshLoading = state.episodeIndexLoading || state.commentsLoading
    LaunchedEffect(pullRefreshRequested, pullRefreshLoading) {
        if (pullRefreshRequested && !pullRefreshLoading) pullRefreshRequested = false
    }

    val itemFocusRequesters = remember(state.subjectId, state.selectedLocalEpisodeId, panelState.activeSourceId) {
        mutableMapOf<Int, FocusRequester>()
    }
    var pendingTvFocusIndex by remember { mutableStateOf<Int?>(null) }
    var tvInitialFocusDone by remember(state.subjectId, state.selectedLocalEpisodeId, panelState.activeSourceId) { mutableStateOf(false) }
    var userFocusedItemInList by remember(state.subjectId, state.selectedLocalEpisodeId, panelState.activeSourceId) { mutableStateOf(false) }
    var userInteractedToolbar by remember(state.subjectId, state.selectedLocalEpisodeId, panelState.activeSourceId) { mutableStateOf(false) }

    val selectableEpisodes = if (state.isSubjectLevelMode) emptyList() else state.episodeRefs
    val mappedEpisode = state.currentMappedEpisode()
    val supportedSorts = remember(state.source.capabilities.supportedSorts) {
        CommentSortOrder.entries.filter { it in state.source.capabilities.supportedSorts }
    }

    LaunchedEffect(panelState.isTv, panelState.isDrawer, state.commentsLoading, state.visibleComments.size) {
        if (panelState.isTv && panelState.isDrawer && !tvInitialFocusDone && !state.commentsLoading && state.visibleComments.isNotEmpty()) {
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

    val isCollapsedDock = !panelState.isDrawer && panelState.collapsible && !effectiveExpanded
    val renderPanelBody: @Composable () -> Unit = {
        val bgColor = when {
            panelState.isDrawer -> Color.Transparent
            isCollapsedDock -> UvUDesignTokens.overlay.panelSurface
            else -> MaterialTheme.colorScheme.background
        }
        Surface(modifier = modifier, color = bgColor, contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(modifier = if (effectiveExpanded) Modifier.fillMaxSize() else Modifier.fillMaxWidth().navigationBarsPadding()) {
                if (isCollapsedDock) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                CommentPanelHeader(
                    panelState = panelState,
                    callbacks = callbacks,
                    effectiveExpanded = effectiveExpanded,
                    isCollapsedDock = isCollapsedDock,
                    pullRefreshLoading = pullRefreshLoading,
                    onToolbarInteract = { userInteractedToolbar = true },
                    onOpenSourcePicker = { showSourcePicker = true },
                )
                if (effectiveExpanded && panelState.configured && state.subjectId != null &&
                    (selectableEpisodes.isNotEmpty() || (state.comments.isNotEmpty() && supportedSorts.size > 1))
                ) {
                    CommentPanelEpisodeAndSortBar(
                        state = state,
                        selectableEpisodes = selectableEpisodes,
                        mappedEpisode = mappedEpisode,
                        supportedSorts = supportedSorts,
                        onOpenEpisodePicker = {
                            userInteractedToolbar = true
                            showEpisodePicker = true
                        },
                        onSelectSort = { order ->
                            userInteractedToolbar = true
                            state.updateSortOrder(order)
                            scope.launch { listState.scrollToItem(0) }
                        },
                    )
                }
                if (effectiveExpanded) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    CommentPanelBody(
                        panelState = panelState,
                        callbacks = callbacks,
                        listState = listState,
                        pullRefreshRequested = pullRefreshRequested,
                        pullRefreshLoading = pullRefreshLoading,
                        onRequestPullRefresh = {
                            pullRefreshRequested = true
                            state.refresh()
                        },
                        itemFocusRequesters = itemFocusRequesters,
                        onItemFocused = { userFocusedItemInList = true },
                        onPageJump = { pendingTvFocusIndex = it },
                    )
                }
            }
        }
    }

    if (isCollapsedDock) UvUPlayerOverlayTheme(isTv = false) { renderPanelBody() } else renderPanelBody()

    if (showEpisodePicker && selectableEpisodes.isNotEmpty()) {
        CommentEpisodePickerDialog(
            sourceDisplayName = panelState.sourceDisplayName,
            episodes = selectableEpisodes,
            currentEpisodeId = mappedEpisode?.id,
            onSelect = { ep ->
                showEpisodePicker = false
                state.selectRemoteEpisode(ep)
                callbacks.onSelectRemoteEpisode?.invoke(ep)
                scope.launch { listState.scrollToItem(0) }
            },
            onDismiss = { showEpisodePicker = false },
        )
    }

    if (showSourcePicker && panelState.enabledSources.size >= 2) {
        CommentSourcePickerDialog(
            sources = panelState.enabledSources,
            activeSourceId = panelState.activeSourceId,
            onSelect = { id ->
                showSourcePicker = false
                if (id != panelState.activeSourceId) callbacks.onSwitchSource(id)
            },
            onDismiss = { showSourcePicker = false },
        )
    }
}

@Composable
private fun CommentPanelHeader(
    panelState: CommentPanelState,
    callbacks: CommentPanelCallbacks,
    effectiveExpanded: Boolean,
    isCollapsedDock: Boolean,
    pullRefreshLoading: Boolean,
    onToolbarInteract: () -> Unit,
    onOpenSourcePicker: () -> Unit,
) {
    val state = panelState.uiState
    val fgColor = MaterialTheme.colorScheme.onSurface
    val subColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (isCollapsedDock) Modifier.heightIn(min = 48.dp) else Modifier)
            .then(if (!panelState.isDrawer && panelState.collapsible) Modifier.clickable { callbacks.onExpandedChange(!panelState.expanded) } else Modifier)
            .focusGroup()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.cm_panel_title),
                style = if (panelState.isTv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                color = fgColor,
            )
            panelState.attributionSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                val canTapSummary = effectiveExpanded && !panelState.isTv && callbacks.onChangeSubject != null
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (canTapSummary) MaterialTheme.colorScheme.primary else subColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (canTapSummary) {
                        Modifier.clickable {
                            onToolbarInteract()
                            callbacks.onChangeSubject.invoke()
                        }
                    } else Modifier,
                )
            }
        }
        if (effectiveExpanded && panelState.enabledSources.size >= 2) {
            FilledTonalButton(
                onClick = {
                    onToolbarInteract()
                    onOpenSourcePicker()
                },
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 30.dp).tvFocusHighlight(),
            ) {
                Text(
                    text = "${panelState.sourceDisplayName} ▾",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (panelState.configured && state.comments.isNotEmpty()) {
            val displayCount = state.totalCount ?: state.comments.size
            Text(
                pluralStringResource(R.plurals.cm_count_short, displayCount, displayCount),
                style = MaterialTheme.typography.labelMedium,
                color = subColor,
            )
        }
        if (effectiveExpanded) {
            callbacks.onChangeSubject?.let { onChange ->
                IconButton(onClick = { onToolbarInteract(); onChange() }, modifier = Modifier.tvFocusHighlight()) {
                    Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.cm_cd_change_subject, panelState.sourceDisplayName), tint = fgColor)
                }
            }
            IconButton(
                onClick = {
                    onToolbarInteract()
                    if (state.subjectId != null && !pullRefreshLoading) state.refresh()
                },
                enabled = panelState.isTv || (state.subjectId != null && !pullRefreshLoading),
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.cm_cd_refresh), tint = fgColor)
            }
        }
        if (panelState.isDrawer && callbacks.onCloseDrawer != null) {
            IconButton(onClick = callbacks.onCloseDrawer, modifier = Modifier.tvFocusHighlight()) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cm_cd_close_drawer), tint = fgColor)
            }
        } else if (!panelState.isDrawer && panelState.collapsible) {
            Icon(
                imageVector = if (panelState.expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                contentDescription = if (panelState.expanded) stringResource(R.string.cm_cd_collapse) else stringResource(R.string.cm_cd_expand),
                tint = subColor,
            )
        }
    }
}

@Composable
private fun CommentPanelEpisodeAndSortBar(
    state: CommentUiState,
    selectableEpisodes: List<CommentEpisodeRef>,
    mappedEpisode: CommentEpisodeRef?,
    supportedSorts: List<CommentSortOrder>,
    onOpenEpisodePicker: () -> Unit,
    onSelectSort: (CommentSortOrder) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().focusGroup().padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectableEpisodes.isNotEmpty()) {
            val epChipLabel = formatEpisodePickerChipLabel(mappedEpisode)
            FilledTonalButton(
                onClick = onOpenEpisodePicker,
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (mappedEpisode == null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = if (mappedEpisode == null) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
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
                    onClick = { onSelectSort(order) },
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColumnScope.CommentPanelBody(
    panelState: CommentPanelState,
    callbacks: CommentPanelCallbacks,
    listState: LazyListState,
    pullRefreshRequested: Boolean,
    pullRefreshLoading: Boolean,
    onRequestPullRefresh: () -> Unit,
    itemFocusRequesters: MutableMap<Int, FocusRequester>,
    onItemFocused: () -> Unit,
    onPageJump: (Int) -> Unit,
) {
    val state = panelState.uiState
    val subColor = MaterialTheme.colorScheme.onSurfaceVariant
    if (!panelState.configured) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(20.dp),
            ) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(
                    text = stringResource(R.string.cm_identifying),
                    style = if (panelState.isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                    color = subColor,
                )
                callbacks.onChangeSubject?.let { onChange ->
                    TextButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.cm_manual_bind))
                    }
                }
            }
        }
        return
    }

    val commentList: @Composable (Modifier) -> Unit = { listModifier ->
        val pagedModifier = if (panelState.isTv) {
            listModifier.onPreviewKeyEvent { keyEvent ->
                val native = keyEvent.nativeKeyEvent
                if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                val count = state.visibleComments.size
                if (count <= 0) return@onPreviewKeyEvent false
                val step = listState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(3)
                when (native.keyCode) {
                    KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                        onPageJump((listState.firstVisibleItemIndex - step).coerceAtLeast(0))
                        true
                    }
                    KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                        if (state.hasMore && listState.firstVisibleItemIndex + step >= count - 2) state.loadMore()
                        val maxIdx = (state.visibleComments.size - 1).coerceAtLeast(0)
                        onPageJump((listState.firstVisibleItemIndex + step).coerceAtMost(maxIdx))
                        true
                    }
                    else -> false
                }
            }
        } else listModifier

        LazyColumn(state = listState, modifier = pagedModifier) {
            if (state.subjectId == null) {
                item(key = "cm-no-link") { CommentPanelNoLinkCard(panelState, callbacks) }
            } else {
                commentItems(
                    state = state,
                    config = CommentListItemsConfig(
                        sourceDisplayName = panelState.sourceDisplayName,
                        media = panelState.media.copy(isTv = panelState.isTv),
                        requesterForIndex = if (panelState.isTv) {
                            { idx -> itemFocusRequesters.getOrPut(idx) { FocusRequester() } }
                        } else null,
                        onItemFocused = if (panelState.isTv) { { onItemFocused() } } else null,
                    ),
                )
            }
        }
    }

    if (panelState.isTv || state.subjectId == null) {
        commentList(Modifier.fillMaxWidth().weight(1f))
    } else {
        PullToRefreshBox(
            isRefreshing = pullRefreshRequested && pullRefreshLoading,
            onRefresh = { if (!pullRefreshLoading) onRequestPullRefresh() },
            modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
        ) {
            commentList(Modifier.fillMaxSize())
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommentPanelNoLinkCard(
    panelState: CommentPanelState,
    callbacks: CommentPanelCallbacks,
) {
    val subColor = MaterialTheme.colorScheme.onSurfaceVariant
    val maxChips = if (panelState.isTv) 2 else 3
    val inlineCandidates = if (panelState.isManuallyCleared) emptyList() else panelState.suggestedCandidates.take(maxChips)
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = when {
                panelState.isManuallyCleared -> stringResource(R.string.cm_cleared_body)
                panelState.isLowConfidence && inlineCandidates.isNotEmpty() -> stringResource(R.string.cm_low_confidence_skipped)
                panelState.attributionTimedOut -> stringResource(R.string.cm_attribution_timeout_body)
                else -> stringResource(R.string.cm_no_subject_linked, panelState.sourceDisplayName)
            },
            style = if (panelState.isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = subColor,
        )
        if (inlineCandidates.isNotEmpty() && callbacks.onSelectSuggestedCandidate != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.focusGroup(),
            ) {
                inlineCandidates.forEach { cand ->
                    FilledTonalButton(
                        onClick = { callbacks.onSelectSuggestedCandidate.invoke(cand) },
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
            if (panelState.attributionTimedOut && !panelState.isManuallyCleared && callbacks.onRetryAttribution != null) {
                FilledTonalButton(onClick = callbacks.onRetryAttribution, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.cm_retry_identify_action))
                }
            }
            callbacks.onChangeSubject?.let { onChange ->
                FilledTonalButton(onClick = onChange, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.cm_search_and_bind))
                }
            }
            if (panelState.isManuallyCleared) {
                callbacks.onResetAutoMatch?.let { onReset ->
                    OutlinedButton(onClick = onReset, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.cm_reset_auto_action))
                    }
                }
            } else {
                callbacks.onClearMatch?.let { onClear ->
                    OutlinedButton(onClick = onClear, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.cm_clear_action))
                    }
                }
            }
        }
    }
}
