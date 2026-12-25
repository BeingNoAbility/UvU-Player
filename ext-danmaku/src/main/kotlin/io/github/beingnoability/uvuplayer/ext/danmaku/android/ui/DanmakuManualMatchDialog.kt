package io.github.beingnoability.uvuplayer.ext.danmaku.android.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.android.R
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DanmakuManualMatchParams(
    val sources: List<DanmakuSource>,
    val initialSourceId: String,
    val initialKeyword: String,
    val isManuallyCleared: Boolean,
    val queryCandidates: List<String>,
    val episodeHint: Int?,
    val isTv: Boolean,
    val isChinese: Boolean,
    val initialSuggestedSourceId: String? = null,
    val initialSuggestedSeries: List<DanmakuSeriesCandidate> = emptyList(),
    val initialSuggestedItems: List<DanmakuItemCandidate> = emptyList(),
    val initialPreselectedSeries: DanmakuSeriesCandidate? = null,
)

internal data class DanmakuManualMatchCallbacks(
    val onConfirm: (DanmakuSource, DanmakuItemCandidate) -> Unit,
    val onClearMatch: () -> Unit,
    val onResetAutoMatch: () -> Unit,
    val onDismiss: () -> Unit,
)

private data class ManualMatchFocusRequesters(
    val field: FocusRequester = FocusRequester(),
    val firstChip: FocusRequester = FocusRequester(),
    val firstResult: FocusRequester = FocusRequester(),
    val preselectedEp: FocusRequester = FocusRequester(),
)

private sealed interface ManualSearchOutcome {
    data class SeriesLoaded(val series: List<DanmakuSeriesCandidate>, val error: String?) : ManualSearchOutcome
    data class ItemsLoaded(val items: List<DanmakuItemCandidate>, val error: String?) : ManualSearchOutcome
    data class DirectResolved(val candidate: DanmakuItemCandidate?, val error: String?) : ManualSearchOutcome
}

private suspend fun runManualSourceSearch(
    context: Context,
    source: DanmakuSource,
    mode: DanmakuManualMatchMode,
    query: String,
): ManualSearchOutcome = when (mode) {
    DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE -> {
        val res = withContext(Dispatchers.IO) {
            runSuspendCatching { source.resetTransientHealth() }
            source.searchSeries(query)
        }
        res.fold(
            onSuccess = {
                ManualSearchOutcome.SeriesLoaded(
                    series = it,
                    error = if (it.isEmpty()) context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found") else null,
                )
            },
            onFailure = { err ->
                val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                ManualSearchOutcome.SeriesLoaded(
                    series = emptyList(),
                    error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason),
                )
            },
        )
    }
    DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH -> {
        val res = withContext(Dispatchers.IO) {
            runSuspendCatching { source.resetTransientHealth() }
            source.searchItems(query)
        }
        res.fold(
            onSuccess = {
                ManualSearchOutcome.ItemsLoaded(
                    items = it,
                    error = if (it.isEmpty()) context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found") else null,
                )
            },
            onFailure = { err ->
                val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                ManualSearchOutcome.ItemsLoaded(
                    items = emptyList(),
                    error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason),
                )
            },
        )
    }
    DanmakuManualMatchMode.DIRECT_ID_OR_URL -> {
        val res = withContext(Dispatchers.IO) {
            runSuspendCatching { source.resetTransientHealth() }
            source.resolveDirectId(query)
        }
        res.fold(
            onSuccess = { cand ->
                ManualSearchOutcome.DirectResolved(
                    candidate = cand,
                    error = if (cand == null) context.localizedStringOrFallback(R.string.dm_manual_no_results, "No matching results found") else null,
                )
            },
            onFailure = { err ->
                val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
                ManualSearchOutcome.DirectResolved(
                    candidate = null,
                    error = context.localizedStringOrFallback(R.string.dm_manual_search_failed, "Search failed: $reason", reason),
                )
            },
        )
    }
    else -> ManualSearchOutcome.ItemsLoaded(emptyList(), null)
}

private data class SeriesItemsLoadOutcome(
    val succeeded: Boolean,
    val items: List<DanmakuItemCandidate>,
    val error: String?,
)

private suspend fun loadSeriesItemsOutcome(
    context: Context,
    source: DanmakuSource,
    seriesId: String,
): SeriesItemsLoadOutcome {
    val res = withContext(Dispatchers.IO) { source.listSeriesItems(seriesId) }
    return res.fold(
        onSuccess = { eps ->
            SeriesItemsLoadOutcome(
                succeeded = true,
                items = eps,
                error = if (eps.isEmpty()) context.localizedStringOrFallback(R.string.dm_manual_empty_items, "No episodes found") else null,
            )
        },
        onFailure = { err ->
            val reason = err.message ?: context.localizedStringOrFallback(R.string.dm_unknown_error, "Unknown error")
            SeriesItemsLoadOutcome(
                succeeded = false,
                items = emptyList(),
                error = context.localizedStringOrFallback(R.string.dm_manual_items_failed, "Failed to load episodes: $reason", reason),
            )
        },
    )
}

/**
 * 能力自适应弹幕手动匹配弹窗：
 * 按当前选定源的 `capabilities.manualMatchMode` 自适应渲染两步选番选集 / 单步条目检索 / 直填 ID 或 URL，
 * 支持源切换、域级「设为无弹幕（置空）」与「恢复自动匹配」。
 */
@Composable
internal fun DanmakuManualMatchDialog(
    params: DanmakuManualMatchParams,
    callbacks: DanmakuManualMatchCallbacks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedSourceId by remember(params.initialSourceId) { mutableStateOf(params.initialSourceId) }
    val activeSource = params.sources.firstOrNull { it.sourceId == selectedSourceId } ?: params.sources.first()
    val mode = activeSource.capabilities.manualMatchMode

    val chips = remember(params.queryCandidates, params.initialKeyword) {
        buildList {
            if (params.initialKeyword.isNotBlank()) add(params.initialKeyword.trim())
            params.queryCandidates.forEach { q ->
                val t = q.trim()
                if (t.isNotEmpty() && none { it.equals(t, ignoreCase = true) }) add(t)
            }
        }.take(4)
    }

    val useSuggested = selectedSourceId == params.initialSuggestedSourceId
    var step by remember(selectedSourceId) { mutableIntStateOf(1) }
    var keyword by remember(selectedSourceId) {
        mutableStateOf(if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) "" else params.initialKeyword)
    }
    var seriesResults by remember(selectedSourceId) {
        mutableStateOf(if (useSuggested && mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE) params.initialSuggestedSeries else emptyList())
    }
    var itemResults by remember(selectedSourceId) {
        mutableStateOf(if (useSuggested && mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH) params.initialSuggestedItems else emptyList())
    }
    var selectedSeries by remember(selectedSourceId) { mutableStateOf<DanmakuSeriesCandidate?>(null) }
    var loading by remember(selectedSourceId) { mutableStateOf(false) }
    var error by remember(selectedSourceId) { mutableStateOf<String?>(null) }

    val focusRequesters = remember { ManualMatchFocusRequesters() }
    val episodeListState = rememberLazyListState()
    val preselectedIndex = remember(itemResults, params.episodeHint) {
        if (itemResults.isEmpty()) -1
        else if (params.episodeHint != null) {
            itemResults.indexOfFirst { it.episodeNumber?.trim()?.toIntOrNull() == params.episodeHint }.takeIf { it >= 0 } ?: 0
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
            when (val outcome = runManualSourceSearch(context, activeSource, mode, q)) {
                is ManualSearchOutcome.SeriesLoaded -> { seriesResults = outcome.series; error = outcome.error }
                is ManualSearchOutcome.ItemsLoaded -> { itemResults = outcome.items; error = outcome.error }
                is ManualSearchOutcome.DirectResolved -> {
                    if (outcome.candidate != null) callbacks.onConfirm(activeSource, outcome.candidate) else error = outcome.error
                }
            }
            loading = false
        }
    }

    fun openSeries(series: DanmakuSeriesCandidate) {
        scope.launch {
            loading = true
            error = null
            val outcome = loadSeriesItemsOutcome(context, activeSource, series.seriesId)
            if (outcome.succeeded) {
                itemResults = outcome.items
                selectedSeries = series
                step = 2
            }
            error = outcome.error
            loading = false
        }
    }

    LaunchedEffect(selectedSourceId, params.initialPreselectedSeries) {
        val pre = params.initialPreselectedSeries ?: return@LaunchedEffect
        if (selectedSourceId == params.initialSourceId && mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE) {
            selectedSeries = pre
            step = 2
            loading = true
            error = null
            val outcome = loadSeriesItemsOutcome(context, activeSource, pre.seriesId)
            if (outcome.succeeded) itemResults = outcome.items
            error = outcome.error
            loading = false
        }
    }

    LaunchedEffect(selectedSourceId) {
        val hasPrefill = (mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE && (seriesResults.isNotEmpty() || params.initialPreselectedSeries != null)) ||
            (mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH && itemResults.isNotEmpty())
        if (!hasPrefill && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL && params.initialKeyword.isNotBlank()) {
            executeAction(params.initialKeyword)
        }
    }

    ManualMatchFocusEffect(step, loading, seriesResults, itemResults, params.isTv, preselectedIndex, episodeListState, focusRequesters)

    val resetToStepOne = { step = 1; selectedSeries = null; itemResults = emptyList(); error = null }
    ManualMatchDialogShell(
        step = step,
        selectedSeries = selectedSeries,
        stepOneState = ManualStepOneState(activeSource, keyword, chips, seriesResults, itemResults, loading, error),
        params = params,
        preselectedIndex = preselectedIndex,
        episodeListState = episodeListState,
        focusRequesters = focusRequesters,
        actions = ManualMatchDialogActions(
            onSelectSource = { selectedSourceId = it },
            onKeywordChange = { keyword = it },
            onSearch = ::executeAction,
            onOpenSeries = ::openSeries,
            onResetToStepOne = resetToStepOne,
        ),
        callbacks = callbacks,
    )
}

@Composable
private fun ManualMatchFocusEffect(
    step: Int,
    loading: Boolean,
    seriesResults: List<DanmakuSeriesCandidate>,
    itemResults: List<DanmakuItemCandidate>,
    isTv: Boolean,
    preselectedIndex: Int,
    episodeListState: LazyListState,
    focusRequesters: ManualMatchFocusRequesters,
) {
    LaunchedEffect(step, loading, seriesResults, itemResults, isTv) {
        if (!loading) {
            withFrameNanos { }
            withFrameNanos { }
            if (step == 2 && preselectedIndex >= 0) {
                episodeListState.scrollToItem((preselectedIndex - 1).coerceAtLeast(0))
                withFrameNanos { }
                runCatching { focusRequesters.preselectedEp.requestFocus() }
            } else if (isTv && (seriesResults.isNotEmpty() || itemResults.isNotEmpty())) {
                runCatching { focusRequesters.firstResult.requestFocus() }
            } else {
                runCatching { focusRequesters.field.requestFocus() }
            }
        }
    }
}

private data class ManualMatchDialogActions(
    val onSelectSource: (String) -> Unit,
    val onKeywordChange: (String) -> Unit,
    val onSearch: (String?) -> Unit,
    val onOpenSeries: (DanmakuSeriesCandidate) -> Unit,
    val onResetToStepOne: () -> Unit,
)

@Composable
private fun ManualMatchDialogShell(
    step: Int,
    selectedSeries: DanmakuSeriesCandidate?,
    stepOneState: ManualStepOneState,
    params: DanmakuManualMatchParams,
    preselectedIndex: Int,
    episodeListState: LazyListState,
    focusRequesters: ManualMatchFocusRequesters,
    actions: ManualMatchDialogActions,
    callbacks: DanmakuManualMatchCallbacks,
) {
    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 540.dp)
    Dialog(
        onDismissRequest = { if (step == 2) actions.onResetToStepOne() else callbacks.onDismiss() },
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
                if (params.sources.size >= 2 && step == 1) {
                    ManualMatchSourceTabs(params.sources, stepOneState.activeSource.sourceId, params.isChinese, actions.onSelectSource)
                }
                Spacer(Modifier.size(10.dp))
                if (step == 1) {
                    ManualMatchStepOneBody(
                        state = stepOneState,
                        params = params,
                        focusRequesters = focusRequesters,
                        onKeywordChange = actions.onKeywordChange,
                        onSearch = actions.onSearch,
                        onOpenSeries = actions.onOpenSeries,
                        callbacks = callbacks,
                    )
                } else {
                    ManualMatchStepTwoContent(
                        selectedSeries = selectedSeries,
                        itemResults = stepOneState.itemResults,
                        loading = stepOneState.loading,
                        error = stepOneState.error,
                        episodeHint = params.episodeHint,
                        preselectedIndex = preselectedIndex,
                        episodeListState = episodeListState,
                        preselectedEpRequester = focusRequesters.preselectedEp,
                        onSelectItem = { callbacks.onConfirm(stepOneState.activeSource, it) },
                        onBack = actions.onResetToStepOne,
                        onDismiss = callbacks.onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualMatchSourceTabs(
    sources: List<DanmakuSource>,
    activeSourceId: String,
    isChinese: Boolean,
    onSelectSource: (String) -> Unit,
) {
    Spacer(Modifier.size(8.dp))
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().focusGroup()) {
        items(sources, key = { it.sourceId }) { src ->
            FilterChip(
                selected = src.sourceId == activeSourceId,
                onClick = { onSelectSource(src.sourceId) },
                label = { Text(src.displayName.resolve(isChinese), maxLines = 1) },
                modifier = Modifier.tvFocusHighlight(),
            )
        }
    }
}

private data class ManualStepOneState(
    val activeSource: DanmakuSource,
    val keyword: String,
    val chips: List<String>,
    val seriesResults: List<DanmakuSeriesCandidate>,
    val itemResults: List<DanmakuItemCandidate>,
    val loading: Boolean,
    val error: String?,
)

@Composable
private fun ColumnScope.ManualMatchStepOneBody(
    state: ManualStepOneState,
    params: DanmakuManualMatchParams,
    focusRequesters: ManualMatchFocusRequesters,
    onKeywordChange: (String) -> Unit,
    onSearch: (String?) -> Unit,
    onOpenSeries: (DanmakuSeriesCandidate) -> Unit,
    callbacks: DanmakuManualMatchCallbacks,
) {
    val mode = state.activeSource.capabilities.manualMatchMode
    Row(verticalAlignment = Alignment.CenterVertically) {
        TvFriendlyOutlinedTextField(
            value = state.keyword,
            onValueChange = onKeywordChange,
            modifier = Modifier.weight(1f).focusRequester(focusRequesters.field),
            label = {
                Text(
                    if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) {
                        state.activeSource.capabilities.directIdPlaceholder?.resolve(params.isChinese)
                            ?: stringResource(R.string.dm_manual_direct_id_label)
                    } else {
                        stringResource(R.string.dm_manual_keyword_label)
                    },
                )
            },
            config = TvTextFieldConfig(
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(null) }),
                downFocusRequester = when {
                    state.chips.isNotEmpty() && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL -> focusRequesters.firstChip
                    state.seriesResults.isNotEmpty() || state.itemResults.isNotEmpty() -> focusRequesters.firstResult
                    else -> null
                },
            ),
        )
        Spacer(Modifier.size(8.dp))
        Button(onClick = { onSearch(null) }, enabled = params.isTv || !state.loading, modifier = Modifier.tvFocusHighlight()) {
            Text(
                if (mode == DanmakuManualMatchMode.DIRECT_ID_OR_URL) stringResource(R.string.dm_confirm)
                else stringResource(R.string.dm_search),
            )
        }
    }
    if (state.chips.isNotEmpty() && mode != DanmakuManualMatchMode.DIRECT_ID_OR_URL) {
        Spacer(Modifier.size(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().focusGroup()) {
            itemsIndexed(state.chips, key = { _, q -> q }) { idx, cand ->
                FilterChip(
                    selected = state.keyword.trim().equals(cand, ignoreCase = true),
                    onClick = { onSearch(cand) },
                    label = { Text(cand, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp)) },
                    modifier = Modifier.then(if (idx == 0) Modifier.focusRequester(focusRequesters.firstChip) else Modifier).tvFocusHighlight(),
                )
            }
        }
    }
    state.error?.let {
        Spacer(Modifier.size(6.dp))
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.size(8.dp))
    when {
        state.loading -> Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
            CircularProgressIndicator(Modifier.size(28.dp))
        }
        mode == DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE -> ManualMatchSeriesList(
            seriesResults = state.seriesResults,
            firstResultRequester = focusRequesters.firstResult,
            onOpenSeries = onOpenSeries,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        mode == DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH -> ManualMatchItemList(
            itemResults = state.itemResults,
            firstResultRequester = focusRequesters.firstResult,
            onSelectItem = { callbacks.onConfirm(state.activeSource, it) },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        else -> Spacer(Modifier.weight(1f))
    }
    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (params.isManuallyCleared) {
            TextButton(onClick = callbacks.onResetAutoMatch, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.dm_manual_reset_action))
            }
        } else {
            TextButton(onClick = callbacks.onClearMatch, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.dm_manual_clear_action), color = MaterialTheme.colorScheme.error)
            }
        }
        TextButton(onClick = callbacks.onDismiss, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.dm_close))
        }
    }
}

@Composable
private fun ManualMatchSeriesList(
    seriesResults: List<DanmakuSeriesCandidate>,
    firstResultRequester: FocusRequester,
    onOpenSeries: (DanmakuSeriesCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(seriesResults, key = { _, s -> s.seriesId }) { idx, series ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                    .tvFocusHighlight()
                    .clickable { onOpenSeries(series) }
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
}

@Composable
private fun ManualMatchItemList(
    itemResults: List<DanmakuItemCandidate>,
    firstResultRequester: FocusRequester,
    onSelectItem: (DanmakuItemCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(itemResults, key = { _, item -> item.itemId }) { idx, item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                    .tvFocusHighlight()
                    .clickable { onSelectItem(item) }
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
}

@Composable
private fun ColumnScope.ManualMatchStepTwoContent(
    selectedSeries: DanmakuSeriesCandidate?,
    itemResults: List<DanmakuItemCandidate>,
    loading: Boolean,
    error: String?,
    episodeHint: Int?,
    preselectedIndex: Int,
    episodeListState: LazyListState,
    preselectedEpRequester: FocusRequester,
    onSelectItem: (DanmakuItemCandidate) -> Unit,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
) {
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
        return
    }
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
                    .clickable { onSelectItem(ep) }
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
        TextButton(onClick = onBack, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.dm_manual_back))
        }
        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.dm_cancel))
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
