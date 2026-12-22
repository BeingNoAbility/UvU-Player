package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuEpisodeCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuManualSelection
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSourceBackend
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 平台无关弹幕手动匹配弹窗：
 * 仅依赖 [DanmakuSourceBackend]，支持检索作品 → 选定分集，或一键设为「无弹幕（置空）」/「恢复自动匹配」。
 */
@Composable
fun DanmakuManualMatchDialog(
    backend: DanmakuSourceBackend,
    initialKeyword: String,
    isManuallyCleared: Boolean,
    onConfirm: (DanmakuManualSelection) -> Unit,
    onClearMatch: () -> Unit,
    onResetAutoMatch: () -> Unit,
    onDismiss: () -> Unit,
    queryCandidates: List<String> = emptyList(),
    episodeHint: Int? = null,
    isTv: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val chips = remember(queryCandidates, initialKeyword) {
        buildList {
            if (initialKeyword.isNotBlank()) add(initialKeyword.trim())
            queryCandidates.forEach { q ->
                val t = q.trim()
                if (t.isNotEmpty() && none { it.equals(t, ignoreCase = true) }) add(t)
            }
        }.take(4)
    }
    var step by remember { mutableIntStateOf(1) }
    var keyword by remember { mutableStateOf(initialKeyword) }
    var searchResults by remember { mutableStateOf<List<DanmakuSeriesCandidate>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var selectedSeries by remember { mutableStateOf<DanmakuSeriesCandidate?>(null) }
    var episodes by remember { mutableStateOf<List<DanmakuEpisodeCandidate>>(emptyList()) }
    var loadingEps by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val step1FieldRequester = remember { FocusRequester() }
    val firstChipRequester = remember { FocusRequester() }
    val firstResultRequester = remember { FocusRequester() }
    val preselectedEpRequester = remember { FocusRequester() }
    val step2BackRequester = remember { FocusRequester() }
    val episodeListState = rememberLazyListState()

    val preselectedEpisodeIndex = remember(episodes, episodeHint) {
        if (episodes.isEmpty()) -1
        else if (episodeHint != null) {
            episodes.indexOfFirst { it.episodeNumber?.trim()?.toIntOrNull() == episodeHint }
                .takeIf { it >= 0 } ?: 0
        } else {
            0
        }
    }

    fun doSearch(overrideKeyword: String? = null) {
        if (searching) return
        val kw = (overrideKeyword ?: keyword).trim()
        if (kw.isBlank()) return
        if (overrideKeyword != null) keyword = kw
        scope.launch {
            searching = true
            error = null
            val result = withContext(Dispatchers.IO) {
                backend.searchSeries(kw)
            }
            result.onSuccess {
                searchResults = it
                if (it.isEmpty()) {
                    error = context.localizedStringOrFallback(
                        R.string.anime_manual_match_no_results,
                        "No matching anime found",
                    )
                }
            }.onFailure {
                val unknown = context.localizedStringOrFallback(R.string.anime_error_unknown, "Unknown error")
                val reason = it.message ?: unknown
                error = context.localizedStringOrFallback(
                    R.string.anime_manual_match_search_failed,
                    "Search failed: $reason",
                    reason,
                )
            }
            searching = false
        }
    }

    fun selectSeries(series: DanmakuSeriesCandidate) {
        scope.launch {
            loadingEps = true
            error = null
            val result = withContext(Dispatchers.IO) {
                backend.listEpisodes(series.seriesId)
            }
            result.onSuccess { eps ->
                episodes = eps
                selectedSeries = series
                step = 2
                if (eps.isEmpty()) {
                    error = context.localizedStringOrFallback(
                        R.string.anime_manual_match_empty_episodes,
                        "No episodes found for this anime",
                    )
                }
            }.onFailure {
                val unknown = context.localizedStringOrFallback(R.string.anime_error_unknown, "Unknown error")
                val reason = it.message ?: unknown
                error = context.localizedStringOrFallback(
                    R.string.anime_manual_match_episodes_failed,
                    "Failed to load episodes: $reason",
                    reason,
                )
            }
            loadingEps = false
        }
    }

    fun confirmEpisode(ep: DanmakuEpisodeCandidate) {
        val series = selectedSeries ?: return
        onConfirm(
            DanmakuManualSelection(
                providerId = backend.providerId,
                episodeId = ep.episodeId,
                seriesId = series.seriesId,
                seriesTitle = series.title,
                episodeTitle = ep.title,
                episodeNumber = ep.episodeNumber,
            ),
        )
    }

    fun backToSearch() {
        step = 1
        selectedSeries = null
        episodes = emptyList()
        error = null
    }

    LaunchedEffect(Unit) {
        if (initialKeyword.isNotBlank()) doSearch()
    }

    // TV 端有自动检索结果时首焦直接落到 results[0]，无需从键盘输入栏一路下按
    LaunchedEffect(step, searching, searchResults, loadingEps, preselectedEpisodeIndex, isTv) {
        if (step == 1 && !searching) {
            withFrameNanos { }
            withFrameNanos { }
            if (isTv && searchResults.isNotEmpty()) {
                runCatching { firstResultRequester.requestFocus() }
            } else if (isTv && chips.isNotEmpty()) {
                runCatching { firstChipRequester.requestFocus() }
            } else {
                runCatching { step1FieldRequester.requestFocus() }
            }
        } else if (step == 2 && !loadingEps) {
            if (preselectedEpisodeIndex >= 0) {
                episodeListState.scrollToItem((preselectedEpisodeIndex - 1).coerceAtLeast(0))
                withFrameNanos { }
                withFrameNanos { }
                runCatching { preselectedEpRequester.requestFocus() }
            } else {
                withFrameNanos { }
                runCatching { step2BackRequester.requestFocus() }
            }
        }
    }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 540.dp)
    Dialog(
        onDismissRequest = { if (step == 2) backToSearch() else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = dialogMaxHeight),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(16.dp).focusGroup()) {
                Text(
                    if (step == 1) {
                        stringResource(R.string.anime_manual_match_title_step1)
                    } else {
                        stringResource(R.string.anime_manual_match_title_step2)
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(10.dp))

                if (step == 1) {
                    val downTarget = when {
                        chips.isNotEmpty() -> firstChipRequester
                        searchResults.isNotEmpty() -> firstResultRequester
                        else -> null
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TvFriendlyOutlinedTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            label = { Text(stringResource(R.string.anime_manual_match_keyword_label)) },
                            singleLine = true,
                            downFocusRequester = downTarget,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(step1FieldRequester),
                        )
                        Spacer(Modifier.size(8.dp))
                        Button(
                            onClick = { doSearch() },
                            enabled = isTv || !searching,
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Text(stringResource(R.string.anime_search))
                        }
                    }
                    if (chips.isNotEmpty()) {
                        Spacer(Modifier.size(8.dp))
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                        ) {
                            itemsIndexed(chips, key = { _, q -> q }) { idx, candQuery ->
                                FilterChip(
                                    selected = keyword.trim().equals(candQuery, ignoreCase = true),
                                    onClick = { doSearch(candQuery) },
                                    label = {
                                        Text(
                                            text = candQuery,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 160.dp),
                                        )
                                    },
                                    modifier = Modifier
                                        .then(if (idx == 0) Modifier.focusRequester(firstChipRequester) else Modifier)
                                        .tvFocusHighlight(),
                                )
                            }
                        }
                    }
                    error?.let {
                        Spacer(Modifier.size(6.dp))
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.size(8.dp))
                    if (searching) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) { CircularProgressIndicator(modifier = Modifier.size(28.dp)) }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(searchResults, key = { _, a -> a.seriesId }) { idx, series ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { selectSeries(series) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            series.title,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        series.typeLabel?.takeIf { it.isNotBlank() }?.let {
                                            Text(
                                                it,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Icon(
                                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isManuallyCleared) {
                            TextButton(onClick = onResetAutoMatch, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.anime_manual_match_reset_action))
                            }
                        } else {
                            TextButton(onClick = onClearMatch, modifier = Modifier.tvFocusHighlight()) {
                                Text(
                                    stringResource(R.string.anime_manual_match_clear_action),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                            Text(stringResource(R.string.anime_close))
                        }
                    }
                } else {
                    selectedSeries?.let {
                        Text(
                            stringResource(R.string.anime_manual_match_selected, it.title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.size(8.dp))
                    }
                    error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.size(8.dp))
                    }
                    if (loadingEps) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) { CircularProgressIndicator(modifier = Modifier.size(28.dp)) }
                    } else {
                        LazyColumn(
                            state = episodeListState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(episodes, key = { _, ep -> ep.episodeId }) { idx, ep ->
                                val isSuggested = idx == preselectedEpisodeIndex && episodeHint != null
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (isSuggested) Modifier.background(
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                                RoundedCornerShape(10.dp),
                                            ) else Modifier,
                                        )
                                        .then(if (idx == preselectedEpisodeIndex) Modifier.focusRequester(preselectedEpRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { confirmEpisode(ep) }
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = episodeLabel(ep),
                                        modifier = Modifier.weight(1f),
                                        fontWeight = if (isSuggested) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (isSuggested) {
                                        Text(
                                            text = stringResource(R.string.anime_manual_match_current),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    Icon(
                                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.size(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButton(
                                onClick = { backToSearch() },
                                modifier = Modifier.focusRequester(step2BackRequester).tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.anime_manual_match_back_to_search))
                            }
                            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.anime_cancel))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 平台无关评论条目选择弹窗：
 * 仅依赖 [CommentSourceBackend]，支持按标题或 ID 检索绑定，或一键设为「无评论（置空）」/「恢复自动匹配」。
 */
@Composable
fun CommentSubjectPickerDialog(
    backend: CommentSourceBackend,
    initialKeyword: String,
    isManuallyCleared: Boolean,
    initialCandidates: List<CommentSubjectCandidate> = emptyList(),
    onConfirm: (CommentSubjectCandidate) -> Unit,
    onClearMatch: () -> Unit,
    onResetAutoMatch: () -> Unit,
    onDismiss: () -> Unit,
    queryCandidates: List<String> = emptyList(),
    isTv: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val providerName = backend.displayName
    val chips = remember(queryCandidates, initialKeyword) {
        buildList {
            if (initialKeyword.isNotBlank()) add(initialKeyword.trim())
            queryCandidates.forEach { q ->
                val t = q.trim()
                if (t.isNotEmpty() && none { it.equals(t, ignoreCase = true) }) add(t)
            }
        }.take(4)
    }
    var query by remember { mutableStateOf(initialKeyword) }
    var results by remember { mutableStateOf(initialCandidates) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val searchFieldFocusRequester = remember { FocusRequester() }
    val firstChipRequester = remember { FocusRequester() }
    val firstResultRequester = remember { FocusRequester() }

    fun doSearch(overrideQuery: String? = null) {
        if (loading) return
        val trimmed = (overrideQuery ?: query).trim()
        if (trimmed.isEmpty()) return
        if (overrideQuery != null) query = trimmed
        scope.launch {
            loading = true
            error = null
            val res = withContext(Dispatchers.IO) {
                runSuspendCatching { backend.searchSubjects(trimmed, limit = 20) }
            }
            res.onSuccess {
                results = it
                if (it.isEmpty()) {
                    error = context.localizedStringOrFallback(
                        R.string.anime_comment_search_no_results,
                        "No matching $providerName subjects found",
                        providerName,
                    )
                }
            }.onFailure {
                val unknown = context.localizedStringOrFallback(R.string.anime_error_unknown, "Unknown error")
                val reason = it.message ?: unknown
                error = context.localizedStringOrFallback(
                    R.string.anime_bangumi_search_failed,
                    "Query failed: $reason",
                    reason,
                )
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        if (results.isEmpty() && initialKeyword.isNotBlank()) doSearch()
    }

    LaunchedEffect(loading, results, isTv) {
        if (!loading) {
            withFrameNanos { }
            withFrameNanos { }
            if (isTv && results.isNotEmpty()) {
                runCatching { firstResultRequester.requestFocus() }
            } else if (isTv && chips.isNotEmpty()) {
                runCatching { firstChipRequester.requestFocus() }
            } else {
                runCatching { searchFieldFocusRequester.requestFocus() }
            }
        }
    }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 540.dp)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = dialogMaxHeight),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(16.dp).focusGroup()) {
                Text(
                    text = if (backend.supportsDirectSubjectIdSearch) {
                        stringResource(R.string.anime_comment_picker_title_with_id, providerName)
                    } else {
                        stringResource(R.string.anime_comment_picker_title, providerName)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(10.dp))
                val downTarget = when {
                    chips.isNotEmpty() -> firstChipRequester
                    results.isNotEmpty() -> firstResultRequester
                    else -> null
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TvFriendlyOutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = {
                            Text(
                                if (backend.supportsDirectSubjectIdSearch) {
                                    stringResource(R.string.anime_comment_picker_label_with_id)
                                } else {
                                    stringResource(R.string.anime_comment_picker_label)
                                },
                            )
                        },
                        singleLine = true,
                        downFocusRequester = downTarget,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(searchFieldFocusRequester),
                    )
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { doSearch() }, enabled = isTv || !loading, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.anime_search))
                    }
                }
                if (chips.isNotEmpty()) {
                    Spacer(Modifier.size(8.dp))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                    ) {
                        itemsIndexed(chips, key = { _, q -> q }) { idx, candQuery ->
                            FilterChip(
                                selected = query.trim().equals(candQuery, ignoreCase = true),
                                onClick = { doSearch(candQuery) },
                                label = {
                                    Text(
                                        text = candQuery,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 160.dp),
                                    )
                                },
                                modifier = Modifier
                                    .then(if (idx == 0) Modifier.focusRequester(firstChipRequester) else Modifier)
                                    .tvFocusHighlight(),
                            )
                        }
                    }
                }
                error?.let {
                    Spacer(Modifier.size(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.size(8.dp))
                if (loading) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        itemsIndexed(results, key = { _, c -> c.subjectId }) { idx, candidate ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                                    .tvFocusHighlight()
                                    .clickable { onConfirm(candidate) }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(candidate.title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val epCountLabel = candidate.episodeCount?.takeIf { it > 0 }?.let {
                                        stringResource(R.string.anime_bangumi_episode_count, it)
                                    }
                                    val meta = buildList {
                                        add("ID:${candidate.subjectId}")
                                        candidate.date?.takeIf { it.isNotBlank() }?.let(::add)
                                        epCountLabel?.let(::add)
                                    }.joinToString(" · ")
                                    Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().focusGroup(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isManuallyCleared) {
                        TextButton(onClick = onResetAutoMatch, modifier = Modifier.tvFocusHighlight()) {
                            Text(stringResource(R.string.anime_comment_reset_auto_action))
                        }
                    } else {
                        TextButton(onClick = onClearMatch, modifier = Modifier.tvFocusHighlight()) {
                            Text(
                                stringResource(R.string.anime_comment_clear_action),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Text(stringResource(R.string.anime_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun episodeLabel(ep: DanmakuEpisodeCandidate): String {
    val num = ep.episodeNumber?.takeIf { it.isNotBlank() }
    val title = ep.title
    return when {
        num != null && title.isNotBlank() -> stringResource(R.string.anime_episode_number_with_title, num, title)
        num != null -> stringResource(R.string.anime_episode_number_short, num)
        title.isNotBlank() -> title
        else -> "episodeId=${ep.episodeId}"
    }
}
