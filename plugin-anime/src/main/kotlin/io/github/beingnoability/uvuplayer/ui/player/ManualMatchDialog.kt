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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCatalog
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayAnimeSummary
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayApi
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayEpisode
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ManualMatchSelection(
    val episodeId: Long,
    val animeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    val episodeNumber: String? = null,
)

@Composable
fun ManualMatchDialog(
    api: DandanplayApi,
    initialKeyword: String,
    onConfirm: (ManualMatchSelection) -> Unit,
    onDismiss: () -> Unit,
    queryCandidates: List<String> = emptyList(),
    episodeHint: Int? = null,
    isTv: Boolean = false,
) {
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
    var searchResults by remember { mutableStateOf<List<DandanplayAnimeSummary>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var selectedAnime by remember { mutableStateOf<DandanplayAnimeSummary?>(null) }
    var episodes by remember { mutableStateOf<List<DandanplayEpisode>>(emptyList()) }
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
        val kw = (overrideKeyword ?: keyword).trim()
        if (kw.isBlank()) return
        if (overrideKeyword != null) keyword = kw
        scope.launch {
            searching = true
            error = null
            val result = withContext(Dispatchers.IO) {
                runSuspendCatching { api.searchAnime(kw).animes }
            }
            result.onSuccess {
                searchResults = it
                if (it.isEmpty()) error = "未找到匹配的番剧"
            }.onFailure {
                error = "搜索失败: ${it.message ?: "未知错误"}"
            }
            searching = false
        }
    }

    fun selectAnime(anime: DandanplayAnimeSummary) {
        scope.launch {
            loadingEps = true
            error = null
            val result = withContext(Dispatchers.IO) {
                runSuspendCatching { api.bangumi(anime.animeId).bangumi?.episodes.orEmpty() }
            }
            result.onSuccess { eps ->
                episodes = eps
                selectedAnime = anime
                step = 2
                if (eps.isEmpty()) error = "该剧集列表为空"
            }.onFailure {
                error = "获取剧集失败: ${it.message ?: "未知错误"}"
            }
            loadingEps = false
        }
    }

    fun confirmEpisode(ep: DandanplayEpisode) {
        val anime = selectedAnime ?: return
        onConfirm(
            ManualMatchSelection(
                episodeId = ep.episodeId,
                animeId = anime.animeId,
                animeTitle = anime.animeTitle,
                episodeTitle = ep.episodeTitle,
                episodeNumber = ep.episodeNumber,
            ),
        )
    }

    fun backToSearch() {
        step = 1
        selectedAnime = null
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

    AppBackHandler(enabled = step == 2) { backToSearch() }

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
                    if (step == 1) "手动匹配弹幕" else "点按剧集直接匹配",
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
                            label = { Text("番剧名称") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(step1FieldRequester)
                                .then(
                                    if (downTarget != null) Modifier.focusProperties { down = downTarget }
                                    else Modifier,
                                ),
                        )
                        Spacer(Modifier.size(8.dp))
                        Button(
                            onClick = { doSearch() },
                            enabled = !searching,
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Text("搜索")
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
                            itemsIndexed(searchResults, key = { _, a -> a.animeId }) { idx, anime ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (idx == 0) Modifier.focusRequester(firstResultRequester) else Modifier)
                                        .tvFocusHighlight()
                                        .clickable { selectAnime(anime) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            anime.animeTitle,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        anime.typeDescription?.takeIf { it.isNotBlank() }?.let {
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
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                            Text("关闭")
                        }
                    }
                } else {
                    selectedAnime?.let {
                        Text(
                            "已选: ${it.animeTitle}",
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
                                            text = "当前匹配",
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
                                Text("返回搜索")
                            }
                            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                                Text("取消")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ManualBangumiSubjectDialog(
    catalog: BangumiCatalog,
    initialKeyword: String,
    initialCandidates: List<BangumiCandidate> = emptyList(),
    onConfirm: (BangumiCandidate) -> Unit,
    onDismiss: () -> Unit,
    queryCandidates: List<String> = emptyList(),
    isTv: Boolean = false,
) {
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
        val trimmed = (overrideQuery ?: query).trim()
        if (trimmed.isEmpty()) return
        if (overrideQuery != null) query = trimmed
        scope.launch {
            loading = true
            error = null
            val res = withContext(Dispatchers.IO) {
                runSuspendCatching {
                    val subjectId = trimmed.toLongOrNull()
                    if (subjectId != null && subjectId > 0L) {
                        listOfNotNull(catalog.getSubject(subjectId))
                    } else {
                        catalog.search(trimmed, limit = 20, types = listOf(2, 6))
                    }
                }
            }
            res.onSuccess {
                results = it
                if (it.isEmpty()) error = "未找到匹配的 Bangumi 动画条目"
            }.onFailure {
                error = "查询失败: ${it.message ?: "未知错误"}"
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
                Text("更换 Bangumi 条目（支持名称或数字 ID）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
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
                        label = { Text("动画名或 Subject ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(searchFieldFocusRequester)
                            .then(
                                if (downTarget != null) Modifier.focusProperties { down = downTarget }
                                else Modifier,
                            ),
                    )
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { doSearch() }, enabled = !loading, modifier = Modifier.tvFocusHighlight()) {
                        Text("搜索")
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
                                    val meta = buildList {
                                        add("ID:${candidate.subjectId}")
                                        candidate.date?.takeIf { it.isNotBlank() }?.let(::add)
                                        candidate.episodeCount?.takeIf { it > 0 }?.let { add("${it}集") }
                                    }.joinToString(" · ")
                                    Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                            }
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) { Text("取消") }
                }
            }
        }
    }
}

private fun episodeLabel(ep: DandanplayEpisode): String {
    val num = ep.episodeNumber?.takeIf { it.isNotBlank() }
    val title = ep.episodeTitle
    return when {
        num != null && title.isNotBlank() -> "第${num}话  $title"
        num != null -> "第${num}话"
        title.isNotBlank() -> title
        else -> "episodeId=${ep.episodeId}"
    }
}
