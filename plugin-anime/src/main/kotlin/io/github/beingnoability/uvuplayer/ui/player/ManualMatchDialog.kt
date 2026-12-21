package io.github.beingnoability.uvuplayer.ui.player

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
)

@Composable
fun ManualMatchDialog(
    api: DandanplayApi,
    initialKeyword: String,
    onConfirm: (ManualMatchSelection) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableIntStateOf(1) }
    var keyword by remember { mutableStateOf(initialKeyword) }
    var searchResults by remember { mutableStateOf<List<DandanplayAnimeSummary>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var selectedAnime by remember { mutableStateOf<DandanplayAnimeSummary?>(null) }
    var episodes by remember { mutableStateOf<List<DandanplayEpisode>>(emptyList()) }
    var selectedEpisode by remember { mutableStateOf<DandanplayEpisode?>(null) }
    var loadingEps by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val step1FocusRequester = remember { FocusRequester() }
    val step2FocusRequester = remember { FocusRequester() }

    fun doSearch() {
        val kw = keyword.trim()
        if (kw.isBlank()) return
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
                selectedEpisode = null
                step = 2
                if (eps.isEmpty()) error = "该剧集列表为空"
            }.onFailure {
                error = "获取剧集失败: ${it.message ?: "未知错误"}"
            }
            loadingEps = false
        }
    }

    fun confirm() {
        val anime = selectedAnime ?: return
        val ep = selectedEpisode ?: episodes.firstOrNull() ?: return
        onConfirm(ManualMatchSelection(ep.episodeId, anime.animeId, anime.animeTitle, ep.episodeTitle))
    }

    fun backToSearch() {
        step = 1
        selectedAnime = null
        episodes = emptyList()
        selectedEpisode = null
        error = null
    }

    LaunchedEffect(Unit) {
        if (initialKeyword.isNotBlank()) doSearch()
    }
    LaunchedEffect(step, loadingEps) {
        if (step == 1) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { step1FocusRequester.requestFocus() }
        } else if (!loadingEps) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { step2FocusRequester.requestFocus() }
        }
    }

    AppBackHandler(enabled = step == 2) { backToSearch() }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 520.dp)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = dialogMaxHeight),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(16.dp).focusGroup()) {
                Text(
                    if (step == 1) "手动匹配弹幕" else "选择剧集",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(12.dp))

                if (step == 1) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TvFriendlyOutlinedTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            label = { Text("番剧名称") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                            modifier = Modifier.weight(1f).focusRequester(step1FocusRequester),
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
                    error?.let {
                        Spacer(Modifier.size(8.dp))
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
                            items(searchResults, key = { it.animeId }) { anime ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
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
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(episodes, key = { it.episodeId }) { ep ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tvFocusHighlight()
                                        .clickable { selectedEpisode = ep }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = selectedEpisode?.episodeId == ep.episodeId,
                                        onClick = null,
                                    )
                                    Spacer(Modifier.size(8.dp))
                                    Text(episodeLabel(ep))
                                }
                            }
                        }
                        Spacer(Modifier.size(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButton(onClick = { backToSearch() }, modifier = Modifier.tvFocusHighlight()) {
                                Text("返回搜索")
                            }
                            Button(
                                onClick = { confirm() },
                                modifier = Modifier.focusRequester(step2FocusRequester).tvFocusHighlight(),
                            ) {
                                Text(
                                    when {
                                        selectedEpisode != null -> "确认匹配"
                                        episodes.isNotEmpty() -> "使用第一集"
                                        else -> "确认"
                                    },
                                )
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
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(initialKeyword) }
    var results by remember { mutableStateOf(initialCandidates) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val searchFieldFocusRequester = remember { FocusRequester() }

    fun doSearch() {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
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
        withFrameNanos { }
        withFrameNanos { }
        runCatching { searchFieldFocusRequester.requestFocus() }
    }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val dialogMaxHeight = (windowHeightDp * 0.86f).coerceIn(240.dp, 520.dp)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = dialogMaxHeight),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(16.dp).focusGroup()) {
                Text("更换 Bangumi 条目（支持名称或数字 ID）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.size(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TvFriendlyOutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("动画名或 Subject ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                        modifier = Modifier.weight(1f).focusRequester(searchFieldFocusRequester),
                    )
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { doSearch() }, enabled = !loading, modifier = Modifier.tvFocusHighlight()) {
                        Text("搜索")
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
                        items(results, key = { it.subjectId }) { candidate ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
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
