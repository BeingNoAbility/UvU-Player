package io.github.beingnoability.uvuplayer.ext.danmaku.android.ui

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
import androidx.compose.foundation.lazy.items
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
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.android.R
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 能力自适应弹幕手动匹配弹窗：
 * 按当前选定源的 `capabilities.manualMatchMode` 自适应渲染两步选番选集 / 单步条目检索 / 直填 ID 或 URL，
 * 支持源切换、域级「设为无弹幕（置空）」与「恢复自动匹配」。
 */
@Composable
internal fun DanmakuManualMatchDialog(
    sources: List<DanmakuSource>,
    initialSourceId: String,
    initialKeyword: String,
    isManuallyCleared: Boolean,
    queryCandidates: List<String>,
    episodeHint: Int?,
    isTv: Boolean,
    isChinese: Boolean,
    initialSuggestedSourceId: String? = null,
    initialSuggestedSeries: List<DanmakuSeriesCandidate> = emptyList(),
    initialSuggestedItems: List<DanmakuItemCandidate> = emptyList(),
    initialPreselectedSeries: DanmakuSeriesCandidate? = null,
    onConfirm: (DanmakuSource, DanmakuItemCandidate) -> Unit,
    onClearMatch: () -> Unit,
    onResetAutoMatch: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedSourceId by remember(initialSourceId) { mutableStateOf(initialSourceId) }
    val activeSource = sources.firstOrNull { it.sourceId == selectedSourceId } ?: sources.first()
    val mode = activeSource.capabilities.manualMatchMode

    val chips = remember(queryCandidates, initialKeyword) {
        buildList {
            if (initialKeyword.isNotBlank()) add(initialKeyword.trim())
            queryCandidates.forEach { q ->
                val t = q.trim()
                if (t.isNotEmpty() && none { it.equals(t, ignoreCase = true) }) add(t)
            }
        }.take(4)
    }

    val useSuggested = selectedSourceId == initialSuggestedSourceId
    var step by remember(selectedSourceId) { mutableIntStateOf(1) }
    var keyword by remember(selectedSourceId) { mutableStateOf(if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) "" else initialKeyword) }
    var seriesResults by remember(selectedSourceId) {
        mutableStateOf(if (useSuggested && mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE) initialSuggestedSeries else emptyList())
    }
    var itemResults by remember(selectedSourceId) {
        mutableStateOf(if (useSuggested && mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH) initialSuggestedItems else emptyList())
    }
    var selectedSeries by remember(selectedSourceId) { mutableStateOf<DanmakuSeriesCandidate?>(null) }
    var loading by remember(selectedSourceId) { mutableStateOf(false) }
    var error by remember(selectedSourceId) { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedSourceId, initialPreselectedSeries) {
        val pre = initialPreselectedSeries ?: return@LaunchedEffect
        if (selectedSourceId == initialSourceId && mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE) {
            selectedSeries = pre
            step = 2
            loading = true
            error = null
            val res = withContext(Dispatchers.IO) { activeSource.listSeriesItems(pre.seriesId) }
            res.onSuccess {
                itemResults = it
                if (it.isEmpty()) error = context.localizedStringOrFallback(R.string.dm_manual_empty_items, "No episodes found")
            }.onFailure { err ->
                val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                error = context.localizedStringOrFallback(R.string.dm_manual_items_failed, "Failed to load episodes: $reason", reason)
            }
            loading = false
        }
    }

    val fieldRequester = remember { FocusRequester() }
    val firstChipRequester = remember { FocusRequester() }
    val firstResultRequester = remember { FocusRequester() }
    val preselectedEpRequester = remember { FocusRequester() }
    val episodeListState = rememberLazyListState()

    val preselectedIndex = remember(itemResults, episodeHint) {
        if (itemResults.isEmpty()) -1
        else if (episodeHint != null) {
            itemResults.indexOfFirst { it.episodeNumber?.trim()?.toIntOrNull() == episodeHint }
                .takeIf { it >= 0 } ?: 0
        } else 0
    }

    fun executeAction(overrideQuery: String? = null) {
        if (loading) return
        val q = (overrideQuery ?: keyword).trim()
        if (q.isEmpty()) return
        if (overrideQuery != null) keyword = q
        scope.launch {
            loading = true
            error = null
            when (mode) {
                DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE -> {
                    val res = withContext(Dispatchers.IO) {
                        io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching { activeSource.resetTransientHealth() }
                        activeSource.searchSeries(q)
                    }
                    res.onSuccess {
                        seriesResults = it
                        if (it.isEmpty()) error = context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found")
                    }.onFailure { err ->
                        val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                        error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason)
                    }
                }
                DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH -> {
                    val res = withContext(Dispatchers.IO) {
                        io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching { activeSource.resetTransientHealth() }
                        activeSource.searchItems(q)
                    }
                    res.onSuccess {
                        itemResults = it
                        if (it.isEmpty()) error = context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found")
                    }.onFailure { err ->
                        val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                        error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason)
                    }
                }
                DanmakuManualMatchMode.DIRECT_ID_OR_URL -> {
                    val res = withContext(Dispatchers.IO) {
                        io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching { activeSource.resetTransientHealth() }
                        activeSource.resolveDirectId(q)
                    }
                    res.onSuccess { cand ->
                        if (cand != null) {
                            onConfirm(activeSource, cand)
                        } else {
                            error = context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found")
                        }
                    }.onFailure { err ->
                        val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                        error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason)
                    }
                }
                else -> Unit
            }
            loading = false
        }
    }

    fun openSeries(series: DanmakuSeriesCandidate) {
        scope.launch {
            loading = true
            error = null
            val res = withContext(Dispatchers.IO) { activeSource.listSeriesItems(series.seriesId) }
            res.onSuccess { eps ->
                itemResults = eps
                selectedSeries = series
                step = 2
                if (eps.isEmpty()) error = context.localizedStringOrFallback(R.string.dm_manual_empty_items, "No episodes found")
            }.onFailure { err ->
                val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                error = context.localizedStringOrFallback(R.string.dm_manual_items_failed, "Failed to load episodes: $reason", reason)
            }
            loading = false
        }
    }

    LaunchedEffect(selectedSourceId) {
        val hasPrefill = (mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE && (seriesResults.isNotEmpty() || initialPreselectedSeries != null)) ||
            (mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH && itemResults.isNotEmpty())
        if (!hasPrefill && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL && initialKeyword.isNotBlank()) {
            executeAction(initialKeyword)
        }
    }

    LaunchedEffect(step, loading, seriesResults, itemResults, isTv) {
        if (!loading) {
            withFrameNanos { }
            withFrameNanos { }
            if (step == 2 && preselectedIndex >= 0) {
                episodeListState.scrollToItem((preselectedIndex - 1).coerceAtLeast(0))
                withFrameNanos { }
                runCatching { preselectedEpRequester.requestFocus() }
            } else if (isTv && (seriesResults.isNotEmpty() || itemResults.isNotEmpty())) {
                runCatching { firstResultRequester.requestFocus() }
            } else {
                runCatching { fieldRequester.requestFocus() }
            }
        }
    }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 540.dp)
    Dialog(
        onDismissRequest = {
            if (step == 2) {
                step = 1
                selectedSeries = null
                itemResults = emptyList()
                error = null
            } else {
                onDismiss()
            }
        },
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
                    if (step == 1) stringResource(R.string.dm_manual_title_step1) else stringResource(R.string.dm_manual_title_step2),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                if (sources.size >= 2 && step == 1) {
                    Spacer(Modifier.size(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().focusGroup()) {
                        items(sources, key = { it.sourceId }) { src ->
                            FilterChip(
                                selected = src.sourceId == activeSource.sourceId,
                                onClick = { selectedSourceId = src.sourceId },
                                label = { Text(src.displayName.resolve(isChinese), maxLines = 1) },
                                modifier = Modifier.tvFocusHighlight(),
                            )
                        }
                    }
                }
                Spacer(Modifier.size(10.dp))

                if (step == 1) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TvFriendlyOutlinedTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            label = {
                                Text(
                                    if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) {
                                        activeSource.capabilities.directIdPlaceholder?.resolve(isChinese)
                                            ?: stringResource(R.string.dm_manual_direct_id_label)
                                    } else {
                                        stringResource(R.string.dm_manual_keyword_label)
                                    },
                                )
                            },
                            singleLine = true,
                            downFocusRequester = when {
                                chips.isNotEmpty() && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL -> firstChipRequester
                                seriesResults.isNotEmpty() || itemResults.isNotEmpty() -> firstResultRequester
                                else -> null
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { executeAction() }),
                            modifier = Modifier.weight(1f).focusRequester(fieldRequester),
                        )
                        Spacer(Modifier.size(8.dp))
                        Button(onClick = { executeAction() }, enabled = isTv || !loading, modifier = Modifier.tvFocusHighlight()) {
                            Text(
                                if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) stringResource(R.string.dm_confirm)
                                else stringResource(R.string.dm_search),
                            )
                        }
                    }
                    if (chips.isNotEmpty() && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL) {
                        Spacer(Modifier.size(8.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().focusGroup()) {
                            itemsIndexed(chips, key = { _, q -> q }) { idx, cand ->
                                FilterChip(
                                    selected = keyword.trim().equals(cand, ignoreCase = true),
                                    onClick = { executeAction(cand) },
                                    label = { Text(cand, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp)) },
                                    modifier = Modifier.then(if (idx == 0) Modifier.focusRequester(firstChipRequester) else Modifier).tvFocusHighlight(),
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
                    } else if (mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE) {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(seriesResults, key = { _, s -> s.seriesId }) { idx, series ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { openSeries(series) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(series.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                        series.typeLabel?.takeIf { it.isNotBlank() }?.let {
                                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    } else if (mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH) {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(itemResults, key = { _, item -> item.itemId }) { idx, item ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { onConfirm(activeSource, item) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                        if (item.seriesTitle.isNotBlank()) {
                                            Text(item.seriesTitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isManuallyCleared) {
                            TextButton(onClick = onResetAutoMatch, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.dm_manual_reset_action))
                            }
                        } else {
                            TextButton(onClick = onClearMatch, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.dm_manual_clear_action), color = MaterialTheme.colorScheme.error)
                            }
                        }
                        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                            Text(stringResource(R.string.dm_close))
                        }
                    }
                } else {
                    selectedSeries?.let {
                        Text(
                            stringResource(R.string.dm_manual_selected, it.title),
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
                    if (loading) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator(Modifier.size(28.dp))
                        }
                    } else {
                        LazyColumn(
                            state = episodeListState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(itemResults, key = { _, ep -> ep.itemId }) { idx, ep ->
                                val suggested = idx == preselectedIndex && episodeHint != null
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (suggested) Modifier.background(
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                                RoundedCornerShape(10.dp),
                                            ) else Modifier,
                                        )
                                        .then(if (idx == preselectedIndex) Modifier.focusRequester(preselectedEpRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { onConfirm(activeSource, ep) }
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = formatItemLabel(ep),
                                        modifier = Modifier.weight(1f),
                                        fontWeight = if (suggested) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (suggested) {
                                        Text(
                                            stringResource(R.string.dm_manual_current),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        Spacer(Modifier.size(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(
                                onClick = {
                                    step = 1
                                    selectedSeries = null
                                    itemResults = emptyList()
                                    error = null
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.dm_manual_back))
                            }
                            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.dm_cancel))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun formatItemLabel(item: DanmakuItemCandidate): String {
    val num = item.episodeNumber?.takeIf { it.isNotBlank() }
    val title = item.title
    return when {
        num != null && title.isNotBlank() -> stringResource(R.string.dm_episode_number_with_title, num, title)
        num != null -> stringResource(R.string.dm_episode_number_short, num)
        title.isNotBlank() -> title
        else -> item.itemId
    }
}
