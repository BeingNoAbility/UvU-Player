package io.github.beingnoability.uvuplayer.ui.source

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUMediaSourceRow
import io.github.beingnoability.uvuplayer.ui.components.UvUProtocolIconBadge
import io.github.beingnoability.uvuplayer.ui.components.formatCleanSourceSubtitle
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

private data class ActiveAddChoice(
    val provider: MediaSourceProvider,
    val choiceId: String,
)

internal data class QuickConnectChoice(
    val provider: MediaSourceProvider,
    val choiceId: String,
    val title: String,
    val description: String,
)

private fun quickConnectDescription(providerId: String, choiceId: String): String = when {
    providerId.equals("LOCAL", ignoreCase = true) && choiceId == LocalMediaSourceProvider.CHOICE_ADD_DIRECT ->
        "选取或输入本机 / USB 视频目录"
    providerId.equals("LOCAL", ignoreCase = true) -> "直接浏览本机视频文件夹"
    providerId.equals("WEBDAV", ignoreCase = true) -> "连接云盘、Alist 或私有 NAS"
    providerId.equals("SMB", ignoreCase = true) -> "局域网 SMB2/3 共享直连播放"
    choiceId.isNotBlank() -> "添加扩展媒体源"
    else -> "添加媒体源"
}

/**
 * 构建空态快速接入卡片列表：
 * - 本地来源按系统是否支持 SAF (`ACTION_OPEN_DOCUMENT_TREE`) 自动择一（无 DocumentsUI 电视直达手动/USB 路径），
 *   使空态稳定呈现干净的 3 张内置快速接入卡（本地目录 / WebDAV / SMB2/3）及任意扩展提供者。
 */
internal fun buildEmptyQuickConnectChoices(
    managedProviders: List<MediaSourceProvider>,
    hasSafTreeHandler: Boolean,
): List<QuickConnectChoice> {
    val ordered = managedProviders.sortedBy { provider ->
        when (provider.providerId.uppercase()) {
            "LOCAL" -> 0
            "WEBDAV" -> 1
            "SMB" -> 2
            else -> 3
        }
    }
    return buildList {
        ordered.forEach { provider ->
            if (provider.providerId.equals("LOCAL", ignoreCase = true)) {
                val preferredId = if (hasSafTreeHandler) {
                    LocalMediaSourceProvider.CHOICE_ADD_SAF
                } else {
                    LocalMediaSourceProvider.CHOICE_ADD_DIRECT
                }
                val chosen = provider.addChoices.firstOrNull { it.choiceId == preferredId }
                    ?: provider.addChoices.firstOrNull()
                    ?: return@forEach
                add(
                    QuickConnectChoice(
                        provider = provider,
                        choiceId = chosen.choiceId,
                        title = "本地目录",
                        description = quickConnectDescription(provider.providerId, chosen.choiceId),
                    ),
                )
            } else {
                provider.addChoices.forEach { choice ->
                    add(
                        QuickConnectChoice(
                            provider = provider,
                            choiceId = choice.choiceId,
                            title = choice.label,
                            description = quickConnectDescription(provider.providerId, choice.choiceId),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * 家电级媒体源管理页：
 * - Phone：圆角卡片 + 40dp 协议徽标 + 清洗副标题 + 空态 3 张快速接入卡；
 * - Android TV：3 列大源卡片网格 + 末尾同流「+ 添加媒体源」卡片（去右上角小 `+`），
 *   空态垂直居中对齐左侧 NavigationRail 杜绝 LEFT 死锁，删后焦点自动回落相邻卡或添加卡。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSourceScreen(
    onOpenBrowser: (providerId: String, itemId: String) -> Unit,
    mediaSourceViewModel: MediaSourceViewModel? = null,
) {
    val context = LocalContext.current.applicationContext
    val viewModel = mediaSourceViewModel ?: viewModel(
        factory = remember(context) { MediaSourceViewModelFactory(context) },
    )
    val allProviders by MediaSourceRegistry.providers.collectAsStateWithLifecycle()
    val managedProviders = remember(allProviders) {
        allProviders.filter { it.addChoices.isNotEmpty() }
    }
    val hasSafTreeHandler = remember(context) { hasOpenDocumentTreeHandler(context) }
    val emptyQuickChoices = remember(managedProviders, hasSafTreeHandler) {
        buildEmptyQuickConnectChoices(managedProviders, hasSafTreeHandler)
    }
    val dialogAddChoices = remember(managedProviders, hasSafTreeHandler) {
        managedProviders.flatMap { provider ->
            val filteredChoices = if (provider.providerId.equals("LOCAL", ignoreCase = true) && !hasSafTreeHandler) {
                provider.addChoices.filterNot { it.choiceId == LocalMediaSourceProvider.CHOICE_ADD_SAF }
                    .ifEmpty { provider.addChoices }
            } else {
                provider.addChoices
            }
            filteredChoices.map { choice ->
                QuickConnectChoice(
                    provider = provider,
                    choiceId = choice.choiceId,
                    title = choice.label,
                    description = quickConnectDescription(provider.providerId, choice.choiceId),
                )
            }
        }
    }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val isTv = rememberIsTvDevice()

    val itemFocusRequesters = remember(uiState.items.map { "${it.providerId}:${it.id}" }) {
        List(uiState.items.size) { FocusRequester() }
    }
    val addCardFocusRequester = remember { FocusRequester() }
    var initialAutoFocused by rememberSaveable { mutableStateOf(false) }
    var pendingRefocusIndex by remember { mutableIntStateOf(-1) }

    var showAddKindDialog by remember { mutableStateOf(false) }
    var activeAddChoice by remember { mutableStateOf<ActiveAddChoice?>(null) }
    var editingItem by remember { mutableStateOf<MediaSourceEntryItem?>(null) }
    var tvActionItem by remember { mutableStateOf<MediaSourceEntryItem?>(null) }
    var tvActionItemIndex by remember { mutableIntStateOf(-1) }
    var pendingRemoveItem by remember { mutableStateOf<Pair<MediaSourceEntryItem, Int>?>(null) }

    LaunchedEffect(managedProviders) {
        viewModel.onProvidersVisible(managedProviders)
    }

    LaunchedEffect(isTv, uiState.items.size) {
        if (!isTv) return@LaunchedEffect
        if (pendingRefocusIndex >= 0) {
            val idx = pendingRefocusIndex
            pendingRefocusIndex = -1
            withFrameNanos { }
            if (uiState.items.isNotEmpty()) {
                val target = idx.coerceIn(0, uiState.items.lastIndex)
                runCatching { itemFocusRequesters.getOrNull(target)?.requestFocus() }
            } else {
                runCatching { addCardFocusRequester.requestFocus() }
            }
        } else if (!initialAutoFocused && uiState.items.isNotEmpty()) {
            initialAutoFocused = true
            withFrameNanos { }
            runCatching { itemFocusRequesters.firstOrNull()?.requestFocus() }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = if (isTv) Color.Transparent else MaterialTheme.colorScheme.background,
        topBar = {
            if (!isTv) {
                TopAppBar(
                    title = { Text("媒体源") },
                    windowInsets = TopAppBarDefaults.windowInsets,
                    actions = {
                        IconButton(
                            onClick = { showAddKindDialog = true },
                            enabled = !(uiState.loading && uiState.items.isEmpty()) &&
                                !(uiState.loadError != null && uiState.items.isEmpty()) &&
                                !uiState.mutationInProgress,
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = "添加媒体源")
                        }
                    },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (isTv) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "媒体源",
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    if (uiState.items.isNotEmpty()) {
                        Text(
                            text = "长按确认键编辑或更多操作",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            uiState.loadError?.let { err ->
                if (uiState.items.isNotEmpty()) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp, vertical = 6.dp),
                    )
                }
            }

            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    uiState.loading && uiState.items.isEmpty() -> UvULoadingPlaceholder()
                    uiState.loadError != null && uiState.items.isEmpty() -> UvUErrorPlaceholder(
                        message = uiState.loadError.orEmpty(),
                        onRetry = { viewModel.refresh(managedProviders, force = true) },
                    )
                    uiState.items.isEmpty() -> {
                        if (isTv) {
                            TvEmptyQuickConnectGrid(
                                choices = emptyQuickChoices,
                                enabled = !uiState.mutationInProgress,
                                firstFocusRequester = addCardFocusRequester,
                                onSelect = { choice ->
                                    activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
                                },
                            )
                        } else {
                            PhoneEmptyQuickConnectList(
                                choices = emptyQuickChoices,
                                enabled = !uiState.mutationInProgress,
                                onSelect = { choice ->
                                    activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
                                },
                            )
                        }
                    }
                    isTv -> {
                        // TV 10-Foot 3 列大源卡片网格 + 末尾同流「+ 添加媒体源」卡片
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier.fillMaxSize().focusGroup(),
                            contentPadding = PaddingValues(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            itemsIndexed(uiState.items, key = { _, it -> "${it.providerId}:${it.id}" }) { index, item ->
                                val provider = MediaSourceRegistry.find(item.providerId)
                                val cleanSubtitle = remember(item.providerId, item.subtitle, item.securityBadge) {
                                    val base = formatCleanSourceSubtitle(item.providerId, item.subtitle)
                                    val badge = item.securityBadge
                                    when {
                                        badge != null && base.isNotBlank() -> "$base · $badge"
                                        badge != null -> badge
                                        else -> base
                                    }
                                }
                                TvMediaSourceCard(
                                    title = item.name,
                                    providerLabel = provider?.displayName ?: item.providerId,
                                    subtitle = cleanSubtitle,
                                    providerId = item.providerId,
                                    isDirectory = item.isDirectory,
                                    errorHint = if (item.credentialUnavailable) "凭据已失效，长按或按菜单键编辑" else null,
                                    enabled = !uiState.mutationInProgress,
                                    onClick = { onOpenBrowser(item.providerId, item.id) },
                                    onOpenMenu = {
                                        tvActionItem = item
                                        tvActionItemIndex = index
                                    },
                                    modifier = itemFocusRequesters.getOrNull(index)
                                        ?.let { Modifier.focusRequester(it) } ?: Modifier,
                                )
                            }
                            item(key = "__tv_add_source_card__") {
                                TvAddMediaSourceCard(
                                    enabled = !uiState.mutationInProgress,
                                    onClick = { showAddKindDialog = true },
                                    modifier = Modifier.focusRequester(addCardFocusRequester),
                                )
                            }
                        }
                    }
                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(uiState.items, key = { "${it.providerId}:${it.id}" }) { item ->
                                val provider = MediaSourceRegistry.find(item.providerId)
                                val cleanSubtitle = remember(item.providerId, item.subtitle, item.securityBadge) {
                                    val cleaned = formatCleanSourceSubtitle(item.providerId, item.subtitle)
                                    val prefix = provider?.displayName ?: item.providerId
                                    listOfNotNull(
                                        prefix.takeIf { it.isNotBlank() },
                                        cleaned.takeIf { it.isNotBlank() },
                                        item.securityBadge?.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ")
                                }
                                UvUMediaSourceRow(
                                    title = item.name,
                                    subtitle = cleanSubtitle,
                                    providerId = item.providerId,
                                    isDirectory = item.isDirectory,
                                    enabled = !uiState.mutationInProgress,
                                    errorHint = if (item.credentialUnavailable) "凭据已失效，请点击更多菜单编辑重输密码" else null,
                                    onClick = { onOpenBrowser(item.providerId, item.id) },
                                    onEdit = if (provider?.supportsEdit(item.id) == true) {
                                        { editingItem = item }
                                    } else {
                                        null
                                    },
                                    onRemove = {
                                        pendingRemoveItem = item to -1
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    tvActionItem?.let { item ->
        val provider = MediaSourceRegistry.find(item.providerId)
        AlertDialog(
            onDismissRequest = { tvActionItem = null },
            title = {
                Text(
                    text = item.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (provider?.supportsEdit(item.id) == true) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(UvUShapes.small)
                                .tvFocusHighlight(shape = UvUShapes.small)
                                .clickable {
                                    tvActionItem = null
                                    editingItem = item
                                }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(Icons.Rounded.Edit, contentDescription = null)
                            Text("编辑连接", style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(UvUShapes.small)
                            .tvFocusHighlight(shape = UvUShapes.small)
                            .clickable {
                                val idx = tvActionItemIndex
                                tvActionItem = null
                                pendingRemoveItem = item to idx
                            }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            "移除媒体源",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tvActionItem = null }, modifier = Modifier.tvFocusHighlight()) {
                    Text("关闭")
                }
            },
        )
    }

    pendingRemoveItem?.let { (item, idx) ->
        val provider = MediaSourceRegistry.find(item.providerId)
        AlertDialog(
            onDismissRequest = { pendingRemoveItem = null },
            title = { Text("移除媒体源") },
            text = {
                Text("确定要移除「${item.name}」吗？仅清除连接配置，不会删除您的视频文件。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemoveItem = null
                        if (provider != null) {
                            if (idx >= 0) pendingRefocusIndex = idx
                            viewModel.removeItem(provider, item.id, managedProviders)
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text("确认移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRemoveItem = null },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("取消") }
            },
        )
    }

    if (showAddKindDialog) {
        AlertDialog(
            onDismissRequest = { showAddKindDialog = false },
            title = { Text("添加媒体源") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    dialogAddChoices.forEach { choice ->
                        KindChoiceRow(choice) {
                            showAddKindDialog = false
                            activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showAddKindDialog = false },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("取消") }
            },
        )
    }

    activeAddChoice?.let { pending ->
        pending.provider.AddChoiceFlow(
            choiceId = pending.choiceId,
            onItemsUpdated = { viewModel.refresh(managedProviders, force = true) },
            onDismiss = { activeAddChoice = null },
            onError = viewModel::reportError,
        )
    }

    editingItem?.let { item ->
        MediaSourceRegistry.find(item.providerId)?.EditItemFlow(
            itemId = item.id,
            onItemsUpdated = { viewModel.refresh(managedProviders, force = true) },
            onDismiss = { editingItem = null },
            onError = viewModel::reportError,
        )
    }
}

@Composable
private fun PhoneEmptyQuickConnectList(
    choices: List<QuickConnectChoice>,
    enabled: Boolean,
    onSelect: (QuickConnectChoice) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "empty_welcome") {
            Column(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Text(
                    text = "接入你的影音库",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "选择一种来源快速开始播放本地或局域网高清视频",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(choices, key = { "${it.provider.providerId}:${it.choiceId}" }) { choice ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = enabled) { onSelect(choice) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    UvUProtocolIconBadge(
                        providerId = choice.provider.providerId,
                        isDirectory = choice.provider.providerId.equals("LOCAL", ignoreCase = true),
                        size = 40.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = choice.title, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = choice.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvEmptyQuickConnectGrid(
    choices: List<QuickConnectChoice>,
    enabled: Boolean,
    firstFocusRequester: FocusRequester,
    onSelect: (QuickConnectChoice) -> Unit,
) {
    // 垂直居中与左侧 NavigationRail 3 项完全齐平，彻底消除 TV 空态按 LEFT 焦点死锁
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "接入你的客厅影音库",
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "选择本地目录、WebDAV 或 SMB2/3 共享即可直接浏览播放",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        Column(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            choices.chunked(3).forEachIndexed { rowIndex, rowChoices ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    rowChoices.forEachIndexed { colIndex, choice ->
                        val isFirstCard = rowIndex == 0 && colIndex == 0
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = UvUShapes.large,
                            modifier = Modifier
                                .weight(1f)
                                .then(if (isFirstCard) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                .tvFocusHighlight(shape = UvUShapes.large, scaleOnFocus = 1.04f)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    enabled = enabled,
                                ) { onSelect(choice) },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                UvUProtocolIconBadge(
                                    providerId = choice.provider.providerId,
                                    isDirectory = choice.provider.providerId.equals("LOCAL", ignoreCase = true),
                                    size = 44.dp,
                                )
                                Text(
                                    text = choice.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = choice.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    repeat(3 - rowChoices.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvMediaSourceCard(
    title: String,
    providerLabel: String,
    subtitle: String,
    providerId: String,
    isDirectory: Boolean,
    errorHint: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    onOpenMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.large,
        modifier = modifier
            .fillMaxWidth()
            .height(142.dp)
            .tvFocusHighlight(shape = UvUShapes.large, scaleOnFocus = 1.04f)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Menu) {
                    onOpenMenu()
                    true
                } else {
                    false
                }
            }
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
                onLongClick = onOpenMenu,
            ),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UvUProtocolIconBadge(
                    providerId = providerId,
                    isDirectory = isDirectory,
                    size = 42.dp,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = providerLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = errorHint ?: subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (errorHint != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TvAddMediaSourceCard(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = UvUShapes.large,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .height(142.dp)
            .tvFocusHighlight(shape = UvUShapes.large, scaleOnFocus = 1.04f)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "添加媒体源",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun KindChoiceRow(choice: QuickConnectChoice, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        UvUProtocolIconBadge(
            providerId = choice.provider.providerId,
            isDirectory = choice.provider.providerId.equals("LOCAL", ignoreCase = true),
            size = 36.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = choice.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = choice.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
