package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CommentSubjectPickerDialog(
    source: CommentSource,
    sourceDisplayName: String,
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
                runSuspendCatching { source.resetTransientHealth() }
                runSuspendCatching { source.searchSubjects(trimmed, limit = 20) }
            }
            res.onSuccess {
                results = it
                if (it.isEmpty()) {
                    error = context.localizedStringOrFallback(
                        R.string.cm_picker_no_results,
                        "No matching $sourceDisplayName subjects found",
                        sourceDisplayName,
                    )
                }
            }.onFailure {
                val unknown = context.localizedStringOrFallback(R.string.cm_unknown_error, "Unknown error")
                val reason = it.message ?: unknown
                error = context.localizedStringOrFallback(R.string.cm_picker_search_failed, "Query failed: $reason", reason)
            }
            loading = false
        }
    }

    LaunchedEffect(source.sourceId) {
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
                    text = if (source.capabilities.supportsDirectSubjectIdSearch) {
                        stringResource(R.string.cm_picker_title_with_id, sourceDisplayName)
                    } else {
                        stringResource(R.string.cm_picker_title, sourceDisplayName)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(10.dp))
                CommentSubjectSearchRow(
                    query = query,
                    supportsDirectId = source.capabilities.supportsDirectSubjectIdSearch,
                    loading = loading,
                    isTv = isTv,
                    fieldRequester = searchFieldFocusRequester,
                    downFocusRequester = when {
                        chips.isNotEmpty() -> firstChipRequester
                        results.isNotEmpty() -> firstResultRequester
                        else -> null
                    },
                    onQueryChange = { query = it },
                    onSearch = { doSearch() },
                )
                if (chips.isNotEmpty()) {
                    CommentSubjectQueryChips(chips, query, firstChipRequester) { doSearch(it) }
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
                    CommentSubjectResultsList(
                        results = results,
                        firstResultRequester = firstResultRequester,
                        onConfirm = onConfirm,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
                CommentSubjectPickerFooter(isManuallyCleared, onResetAutoMatch, onClearMatch, onDismiss)
            }
        }
    }
}

@Composable
private fun CommentSubjectSearchRow(
    query: String,
    supportsDirectId: Boolean,
    loading: Boolean,
    isTv: Boolean,
    fieldRequester: FocusRequester,
    downFocusRequester: FocusRequester?,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TvFriendlyOutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f).focusRequester(fieldRequester),
            label = {
                Text(
                    if (supportsDirectId) stringResource(R.string.cm_picker_label_with_id)
                    else stringResource(R.string.cm_picker_label),
                )
            },
            config = TvTextFieldConfig(
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }),
                downFocusRequester = downFocusRequester,
            ),
        )
        Spacer(Modifier.size(8.dp))
        Button(onClick = onSearch, enabled = isTv || !loading, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.cm_search))
        }
    }
}

@Composable
private fun CommentSubjectQueryChips(
    chips: List<String>,
    currentQuery: String,
    firstChipRequester: FocusRequester,
    onSelectChip: (String) -> Unit,
) {
    Spacer(Modifier.size(8.dp))
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().focusGroup(),
    ) {
        itemsIndexed(chips, key = { _, q -> q }) { idx, candQuery ->
            FilterChip(
                selected = currentQuery.trim().equals(candQuery, ignoreCase = true),
                onClick = { onSelectChip(candQuery) },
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

@Composable
private fun CommentSubjectResultsList(
    results: List<CommentSubjectCandidate>,
    firstResultRequester: FocusRequester,
    onConfirm: (CommentSubjectCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                        pluralStringResource(R.plurals.cm_picker_episode_count, it, it)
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

@Composable
private fun CommentSubjectPickerFooter(
    isManuallyCleared: Boolean,
    onResetAutoMatch: () -> Unit,
    onClearMatch: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isManuallyCleared) {
            TextButton(onClick = onResetAutoMatch, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.cm_reset_auto_action))
            }
        } else {
            TextButton(onClick = onClearMatch, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.cm_clear_action), color = MaterialTheme.colorScheme.error)
            }
        }
        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
            Text(stringResource(R.string.cm_cancel))
        }
    }
}
