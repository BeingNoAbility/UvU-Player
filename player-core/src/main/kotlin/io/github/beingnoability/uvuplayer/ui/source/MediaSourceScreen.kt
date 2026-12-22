package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed as lazyRowItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PinnedFolder
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUMediaSourceRow
import io.github.beingnoability.uvuplayer.ui.components.UvUProtocolIconBadge
import io.github.beingnoability.uvuplayer.ui.components.formatCleanSourceSubtitle
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.settings.TvLanQrBridgeDialog
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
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

private fun quickConnectDescription(
    context: Context?,
    providerId: String,
    choiceId: String,
): String = when {
    providerId.equals("LOCAL", ignoreCase = true) && choiceId == LocalMediaSourceProvider.CHOICE_ADD_DIRECT ->
        context?.localizedStringOrFallback(
            R.string.ui_source_qc_local_direct_desc,
            "Pick or enter a local / USB video folder",
        ) ?: "Pick or enter a local / USB video folder"
    providerId.equals("LOCAL", ignoreCase = true) ->
        context?.localizedStringOrFallback(
            R.string.ui_source_qc_local_desc,
            "Browse video folders on this device",
        ) ?: "Browse video folders on this device"
    providerId.equals("WEBDAV", ignoreCase = true) ->
        context?.localizedStringOrFallback(
            R.string.ui_source_qc_webdav_desc,
            "Connect cloud drive, Alist, or private NAS",
        ) ?: "Connect cloud drive, Alist, or private NAS"
    providerId.equals("SMB", ignoreCase = true) ->
        context?.localizedStringOrFallback(
            R.string.ui_source_qc_smb_desc,
            "Direct LAN SMB2/3 share streaming",
        ) ?: "Direct LAN SMB2/3 share streaming"
    choiceId.isNotBlank() ->
        context?.localizedStringOrFallback(
            R.string.ui_source_qc_ext_desc,
            "Add extension media source",
        ) ?: "Add extension media source"
    else ->
        context?.localizedStringOrFallback(
            R.string.ui_source_add,
            "Add media source",
        ) ?: "Add media source"
}

/**
 * 构建空态快速接入卡片列表：
 * - 本地来源按系统是否支持 SAF (`ACTION_OPEN_DOCUMENT_TREE`) 自动择一（无 DocumentsUI 电视直达手动/USB 路径），
 *   使空态稳定呈现干净的 3 张内置快速接入卡（本地目录 / WebDAV / SMB2/3）及任意扩展提供者。
 */
internal fun buildEmptyQuickConnectChoices(
    managedProviders: List<MediaSourceProvider>,
    hasSafTreeHandler: Boolean,
    context: Context? = null,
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
            val providerChoices = if (context != null) provider.resolveAddChoices(context) else provider.addChoices
            if (provider.providerId.equals("LOCAL", ignoreCase = true)) {
                val preferredId = if (hasSafTreeHandler) {
                    LocalMediaSourceProvider.CHOICE_ADD_SAF
                } else {
                    LocalMediaSourceProvider.CHOICE_ADD_DIRECT
                }
                val chosen = providerChoices.firstOrNull { it.choiceId == preferredId }
                    ?: providerChoices.firstOrNull()
                    ?: return@forEach
                add(
                    QuickConnectChoice(
                        provider = provider,
                        choiceId = chosen.choiceId,
                        title = context?.localizedStringOrFallback(
                            R.string.ui_source_local_folder_title,
                            "Local folder",
                        ) ?: "Local folder",
                        description = quickConnectDescription(context, provider.providerId, chosen.choiceId),
                    ),
                )
            } else {
                providerChoices.forEach { choice ->
                    add(
                        QuickConnectChoice(
                            provider = provider,
                            choiceId = choice.choiceId,
                            title = choice.label,
                            description = quickConnectDescription(context, provider.providerId, choice.choiceId),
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
    onOpenBrowser: (providerId: String, itemId: String, initialPath: String?) -> Unit,
    mediaSourceViewModel: MediaSourceViewModel? = null,
    buildInfo: AppBuildInfo = AppBuildInfo(),
) {
    val uiContext = LocalContext.current
    val context = uiContext.applicationContext
    val viewModel = mediaSourceViewModel ?: viewModel(
        factory = remember(context) { MediaSourceViewModelFactory(context) },
    )
    val allProviders by MediaSourceRegistry.providers.collectAsStateWithLifecycle()
    val managedProviders = remember(allProviders, uiContext) {
        allProviders.filter { it.resolveAddChoices(uiContext).isNotEmpty() }
    }
    val hasSafTreeHandler = remember(context) { hasOpenDocumentTreeHandler(context) }
    val emptyQuickChoices = remember(managedProviders, hasSafTreeHandler, uiContext) {
        buildEmptyQuickConnectChoices(managedProviders, hasSafTreeHandler, uiContext)
    }
    val dialogAddChoices = remember(managedProviders, hasSafTreeHandler, uiContext) {
        managedProviders.flatMap { provider ->
            val resolvedChoices = provider.resolveAddChoices(uiContext)
            val filteredChoices = if (provider.providerId.equals("LOCAL", ignoreCase = true) && !hasSafTreeHandler) {
                resolvedChoices.filterNot { it.choiceId == LocalMediaSourceProvider.CHOICE_ADD_SAF }
                    .ifEmpty { resolvedChoices }
            } else {
                resolvedChoices
            }
            filteredChoices.map { choice ->
                QuickConnectChoice(
                    provider = provider,
                    choiceId = choice.choiceId,
                    title = choice.label,
                    description = quickConnectDescription(uiContext, provider.providerId, choice.choiceId),
                )
            }
        }
    }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val resolvedLoadError = uiState.loadError
        ?: uiState.loadErrorRes?.let { stringResource(it) }
    val listState = rememberLazyListState()
    val isTv = rememberIsTvDevice()
    val windowWidthDp = rememberWindowContainerWidthDp()
    val nonTvGridColumns = when {
        isTv -> 3
        windowWidthDp >= 840.dp -> 3
        windowWidthDp >= 600.dp -> 2
        else -> 1
    }

    val itemFocusRequesters = remember(uiState.items.map { "${it.providerId}:${it.id}" }) {
        List(uiState.items.size) { FocusRequester() }
    }
    val pinFocusRequesters = remember(uiState.pinnedFolders.map { "${it.providerId}:${it.sourceId}:${it.folderPath}" }) {
        List(uiState.pinnedFolders.size) { FocusRequester() }
    }
    val addCardFocusRequester = remember { FocusRequester() }
    var initialAutoFocused by rememberSaveable { mutableStateOf(false) }
    var pendingRefocusIndex by remember { mutableIntStateOf(-1) }
    var pendingPinRefocusIndex by remember { mutableIntStateOf(-1) }

    var showAddKindDialog by remember { mutableStateOf(false) }
    var showTvQrBridge by remember { mutableStateOf(false) }
    var activeAddChoice by remember { mutableStateOf<ActiveAddChoice?>(null) }
    var editingItem by remember { mutableStateOf<MediaSourceEntryItem?>(null) }
    var tvActionItem by remember { mutableStateOf<MediaSourceEntryItem?>(null) }
    var tvActionItemIndex by remember { mutableIntStateOf(-1) }
    var pendingRemoveItem by remember { mutableStateOf<Pair<MediaSourceEntryItem, Int>?>(null) }
    var pendingUnpinFolder by remember { mutableStateOf<Pair<PinnedFolder, Int>?>(null) }

    LaunchedEffect(managedProviders) {
        viewModel.onProvidersVisible(managedProviders)
    }

    LaunchedEffect(isTv, uiState.items.size, uiState.pinnedFolders.size) {
        if (!isTv) return@LaunchedEffect
        if (pendingPinRefocusIndex >= 0) {
            val idx = pendingPinRefocusIndex
            pendingPinRefocusIndex = -1
            withFrameNanos { }
            if (uiState.pinnedFolders.isNotEmpty()) {
                val target = idx.coerceIn(0, uiState.pinnedFolders.lastIndex)
                runCatching { pinFocusRequesters.getOrNull(target)?.requestFocus() }
            } else if (uiState.items.isNotEmpty()) {
                runCatching { itemFocusRequesters.firstOrNull()?.requestFocus() }
            } else {
                runCatching { addCardFocusRequester.requestFocus() }
            }
        } else if (pendingRefocusIndex >= 0) {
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
                    title = { Text(stringResource(R.string.ui_tab_media_source)) },
                    windowInsets = TopAppBarDefaults.windowInsets,
                    actions = {
                        IconButton(
                            onClick = { showAddKindDialog = true },
                            enabled = !(uiState.loading && uiState.items.isEmpty()) &&
                                !(resolvedLoadError != null && uiState.items.isEmpty()) &&
                                !uiState.mutationInProgress,
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.ui_source_add))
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
                        text = stringResource(R.string.ui_tab_media_source),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    if (uiState.items.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.ui_tv_long_press_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            resolvedLoadError?.let { err ->
                if (uiState.items.isNotEmpty()) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp, vertical = 6.dp),
                    )
                }
            }

            if (uiState.pinnedFolders.isNotEmpty() && uiState.items.isNotEmpty()) {
                PinnedFoldersStrip(
                    pins = uiState.pinnedFolders,
                    itemsBySourceKey = remember(uiState.items) {
                        uiState.items.associateBy { "${it.providerId}:${it.id}" }
                    },
                    isTv = isTv,
                    pinFocusRequesters = pinFocusRequesters,
                    onOpen = { pin ->
                        onOpenBrowser(pin.providerId, pin.sourceId, pin.folderPath)
                    },
                    onRequestUnpin = { pin, idx ->
                        pendingUnpinFolder = pin to idx
                    },
                )
            }

            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    uiState.loading && uiState.items.isEmpty() -> UvULoadingPlaceholder()
                    resolvedLoadError != null && uiState.items.isEmpty() -> UvUErrorPlaceholder(
                        message = resolvedLoadError,
                        onRetry = { viewModel.refresh(managedProviders, force = true) },
                    )
                    uiState.items.isEmpty() -> {
                        if (isTv) {
                            TvEmptyQuickConnectGrid(
                                choices = emptyQuickChoices,
                                enabled = !uiState.mutationInProgress,
                                firstFocusRequester = addCardFocusRequester,
                                onOpenQrBridge = { showTvQrBridge = true },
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
                                val cleanSubtitle = remember(uiContext, item.providerId, item.subtitle, item.securityBadge) {
                                    val base = formatCleanSourceSubtitle(uiContext, item.providerId, item.subtitle)
                                    val badge = item.securityBadge
                                    when {
                                        badge != null && base.isNotBlank() -> "$base · $badge"
                                        badge != null -> badge
                                        else -> base
                                    }
                                }
                                TvMediaSourceCard(
                                    title = item.name,
                                    providerLabel = provider?.resolveDisplayName(uiContext) ?: item.providerId,
                                    subtitle = cleanSubtitle,
                                    providerId = item.providerId,
                                    isDirectory = item.isDirectory,
                                    errorHint = if (item.credentialUnavailable) {
                                        stringResource(R.string.ui_source_cred_expired_tv)
                                    } else {
                                        null
                                    },
                                    enabled = !uiState.mutationInProgress,
                                    onClick = { onOpenBrowser(item.providerId, item.id, null) },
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
                    nonTvGridColumns > 1 -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(nonTvGridColumns),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(uiState.items, key = { "${it.providerId}:${it.id}" }) { item ->
                                val provider = MediaSourceRegistry.find(item.providerId)
                                val cleanSubtitle = remember(uiContext, provider, item.providerId, item.subtitle, item.securityBadge) {
                                    val cleaned = formatCleanSourceSubtitle(uiContext, item.providerId, item.subtitle)
                                    val prefix = provider?.resolveDisplayName(uiContext) ?: item.providerId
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
                                    errorHint = if (item.credentialUnavailable) {
                                        stringResource(R.string.ui_source_cred_expired_phone)
                                    } else {
                                        null
                                    },
                                    onClick = { onOpenBrowser(item.providerId, item.id, null) },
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
                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(uiState.items, key = { "${it.providerId}:${it.id}" }) { item ->
                                val provider = MediaSourceRegistry.find(item.providerId)
                                val cleanSubtitle = remember(uiContext, provider, item.providerId, item.subtitle, item.securityBadge) {
                                    val cleaned = formatCleanSourceSubtitle(uiContext, item.providerId, item.subtitle)
                                    val prefix = provider?.resolveDisplayName(uiContext) ?: item.providerId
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
                                    errorHint = if (item.credentialUnavailable) {
                                        stringResource(R.string.ui_source_cred_expired_phone)
                                    } else {
                                        null
                                    },
                                    onClick = { onOpenBrowser(item.providerId, item.id, null) },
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
                            Text(stringResource(R.string.ui_source_edit_connection), style = MaterialTheme.typography.bodyLarge)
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
                            stringResource(R.string.ui_source_remove_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tvActionItem = null }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_close))
                }
            },
        )
    }

    pendingRemoveItem?.let { (item, idx) ->
        val provider = MediaSourceRegistry.find(item.providerId)
        AlertDialog(
            onDismissRequest = { pendingRemoveItem = null },
            title = { Text(stringResource(R.string.ui_source_remove_title)) },
            text = {
                Text(stringResource(R.string.ui_source_remove_body, item.name))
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
                    Text(stringResource(R.string.ui_source_confirm_remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRemoveItem = null },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }

    if (showAddKindDialog) {
        AlertDialog(
            onDismissRequest = { showAddKindDialog = false },
            title = { Text(stringResource(R.string.ui_source_add)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (isTv) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                            shape = UvUShapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(UvUShapes.medium)
                                .tvFocusHighlight(shape = UvUShapes.medium)
                                .clickable {
                                    showAddKindDialog = false
                                    showTvQrBridge = true
                                },
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                Text(
                                    text = stringResource(R.string.p5_tv_bridge_add_source_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.p5_tv_bridge_add_source_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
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
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }

    if (showTvQrBridge) {
        TvLanQrBridgeDialog(
            buildInfo = buildInfo,
            onDismiss = { showTvQrBridge = false },
            onCompleted = { _, _ ->
                viewModel.refresh(managedProviders, force = true)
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

    pendingUnpinFolder?.let { (pin, idx) ->
        AlertDialog(
            onDismissRequest = { pendingUnpinFolder = null },
            title = { Text(stringResource(R.string.ui_source_unpin_title)) },
            text = { Text(stringResource(R.string.ui_source_unpin_body, pin.displayName)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUnpinFolder = null
                        if (isTv) pendingPinRefocusIndex = idx
                        viewModel.unpinFolder(pin)
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(stringResource(R.string.ui_source_confirm_unpin), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingUnpinFolder = null },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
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
                    text = stringResource(R.string.ui_source_empty_phone_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.ui_source_empty_phone_subtitle),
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
    onOpenQrBridge: () -> Unit,
    onSelect: (QuickConnectChoice) -> Unit,
) {
    // 垂直居中与左侧 NavigationRail 3 项完全齐平，彻底消除 TV 空态按 LEFT 焦点死锁
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.ui_source_empty_tv_title),
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.ui_source_empty_tv_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Column(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // TV 首次开箱零打字入口：一键拉起手机扫码推送配置或直接恢复加密备份
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                shape = UvUShapes.large,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(firstFocusRequester)
                    .tvFocusHighlight(shape = UvUShapes.large, scaleOnFocus = 1.02f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = enabled,
                    ) { onOpenQrBridge() },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.p5_tv_bridge_add_source_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.p5_tv_bridge_add_source_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            choices.chunked(3).forEach { rowChoices ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    rowChoices.forEach { choice ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = UvUShapes.large,
                            modifier = Modifier
                                .weight(1f)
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
                text = stringResource(R.string.ui_source_add),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedFoldersStrip(
    pins: List<PinnedFolder>,
    itemsBySourceKey: Map<String, MediaSourceEntryItem>,
    isTv: Boolean,
    pinFocusRequesters: List<FocusRequester>,
    onOpen: (PinnedFolder) -> Unit,
    onRequestUnpin: (PinnedFolder, Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (isTv) 10.dp else 16.dp,
                end = if (isTv) 10.dp else 16.dp,
                top = if (isTv) 0.dp else 6.dp,
                bottom = 8.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.ui_source_pinned_folders),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            lazyRowItemsIndexed(
                pins,
                key = { _, it -> "pin:${it.providerId}:${it.sourceId}:${it.folderPath}" },
            ) { index, pin ->
                val parentName = itemsBySourceKey["${pin.providerId}:${pin.sourceId}"]?.name
                val chipLabel = if (!parentName.isNullOrBlank() && parentName != pin.displayName) {
                    "$parentName · ${pin.displayName}"
                } else {
                    pin.displayName
                }
                val reqMod = pinFocusRequesters.getOrNull(index)?.let { Modifier.focusRequester(it) } ?: Modifier
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(18.dp),
                    modifier = reqMod
                        .widthIn(max = if (isTv) 280.dp else 220.dp)
                        .tvFocusHighlight(shape = RoundedCornerShape(18.dp))
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Menu) {
                                onRequestUnpin(pin, index)
                                true
                            } else {
                                false
                            }
                        }
                        .clip(RoundedCornerShape(18.dp))
                        .combinedClickable(
                            onClick = { onOpen(pin) },
                            onLongClick = { onRequestUnpin(pin, index) },
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = if (isTv) 9.dp else 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bookmark,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = chipLabel,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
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
