package io.github.beingnoability.uvuplayer.ui.source

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PinnedFolder
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.LocalTvHomeContentFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUErrorPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvULoadingPlaceholder
import io.github.beingnoability.uvuplayer.ui.components.UvUMediaSourceRow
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

private class MediaSourceDialogState {
    var showAddKindDialog by mutableStateOf(false)
    var showTvQrBridge by mutableStateOf(false)
    var activeAddChoice by mutableStateOf<ActiveAddChoice?>(null)
    var editingItem by mutableStateOf<MediaSourceEntryItem?>(null)
    var tvActionItem by mutableStateOf<MediaSourceEntryItem?>(null)
    var tvActionItemIndex by mutableIntStateOf(-1)
    var pendingRemoveItem by mutableStateOf<Pair<MediaSourceEntryItem, Int>?>(null)
    var pendingUnpinFolder by mutableStateOf<Pair<PinnedFolder, Int>?>(null)
    var pendingRefocusIndex by mutableIntStateOf(-1)
    var pendingPinRefocusIndex by mutableIntStateOf(-1)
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
        buildDialogAddChoices(managedProviders, hasSafTreeHandler, uiContext)
    }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val resolvedLoadError = uiState.loadError ?: uiState.loadErrorRes?.let { stringResource(it) }
    val listState = rememberLazyListState()
    val isTv = rememberIsTvDevice()
    val windowWidthDp = rememberWindowContainerWidthDp()
    val nonTvGridColumns = when {
        isTv -> 3
        windowWidthDp >= 840.dp -> 3
        windowWidthDp >= 600.dp -> 2
        else -> 1
    }

    val homeContentFocusRequester = if (isTv) LocalTvHomeContentFocusRequester.current else null
    val hasVisiblePins = uiState.pinnedFolders.isNotEmpty() && uiState.items.isNotEmpty()
    val itemFocusRequesters = remember(uiState.items.map { "${it.providerId}:${it.id}" }) {
        List(uiState.items.size) { FocusRequester() }
    }
    val pinFocusRequesters = remember(
        uiState.pinnedFolders.map { "${it.providerId}:${it.sourceId}:${it.folderPath}" },
        hasVisiblePins,
        homeContentFocusRequester,
    ) {
        List(uiState.pinnedFolders.size) { index ->
            if (index == 0 && hasVisiblePins && homeContentFocusRequester != null) {
                homeContentFocusRequester
            } else {
                FocusRequester()
            }
        }
    }
    val addCardFocusRequester = remember { FocusRequester() }
    val emptyFirstFocusRequester = if (isTv && homeContentFocusRequester != null) {
        homeContentFocusRequester
    } else {
        addCardFocusRequester
    }
    val dialogState = remember { MediaSourceDialogState() }

    LaunchedEffect(managedProviders) {
        viewModel.onProvidersVisible(managedProviders)
    }

    MediaSourceTvFocusEffect(
        isTv = isTv,
        itemsCount = uiState.items.size,
        pinsCount = uiState.pinnedFolders.size,
        itemFocusRequesters = itemFocusRequesters,
        pinFocusRequesters = pinFocusRequesters,
        emptyFirstFocusRequester = emptyFirstFocusRequester,
        dialogState = dialogState,
    )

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
                            onClick = { dialogState.showAddKindDialog = true },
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
                MediaSourceTvHeader(hasItems = uiState.items.isNotEmpty())
            }
            if (resolvedLoadError != null && uiState.items.isNotEmpty()) {
                Text(
                    text = resolvedLoadError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp, vertical = 6.dp),
                )
            }
            if (uiState.pinnedFolders.isNotEmpty() && uiState.items.isNotEmpty()) {
                PinnedFoldersStrip(
                    pins = uiState.pinnedFolders,
                    itemsBySourceKey = remember(uiState.items) {
                        uiState.items.associateBy { "${it.providerId}:${it.id}" }
                    },
                    isTv = isTv,
                    pinFocusRequesters = pinFocusRequesters,
                    onOpen = { pin -> onOpenBrowser(pin.providerId, pin.sourceId, pin.folderPath) },
                    onRequestUnpin = { pin, idx -> dialogState.pendingUnpinFolder = pin to idx },
                )
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                MediaSourceBodyContent(
                    uiState = uiState,
                    resolvedLoadError = resolvedLoadError,
                    isTv = isTv,
                    nonTvGridColumns = nonTvGridColumns,
                    emptyQuickChoices = emptyQuickChoices,
                    listState = listState,
                    itemFocusRequesters = itemFocusRequesters,
                    addCardFocusRequester = addCardFocusRequester,
                    dialogState = dialogState,
                    onRetry = { viewModel.refresh(managedProviders, force = true) },
                    onOpenBrowser = onOpenBrowser,
                )
            }
        }
    }

    MediaSourceDialogHost(
        dialogState = dialogState,
        isTv = isTv,
        buildInfo = buildInfo,
        dialogAddChoices = dialogAddChoices,
        managedProviders = managedProviders,
        viewModel = viewModel,
    )
}

private fun buildDialogAddChoices(
    managedProviders: List<MediaSourceProvider>,
    hasSafTreeHandler: Boolean,
    uiContext: android.content.Context,
): List<QuickConnectChoice> = managedProviders.flatMap { provider ->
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

@Composable
private fun MediaSourceTvFocusEffect(
    isTv: Boolean,
    itemsCount: Int,
    pinsCount: Int,
    itemFocusRequesters: List<FocusRequester>,
    pinFocusRequesters: List<FocusRequester>,
    emptyFirstFocusRequester: FocusRequester,
    dialogState: MediaSourceDialogState,
) {
    LaunchedEffect(isTv, itemsCount, pinsCount) {
        if (!isTv) return@LaunchedEffect
        if (dialogState.pendingPinRefocusIndex >= 0) {
            val idx = dialogState.pendingPinRefocusIndex
            dialogState.pendingPinRefocusIndex = -1
            withFrameNanos { }
            when {
                pinsCount > 0 -> runCatching { pinFocusRequesters.getOrNull(idx.coerceIn(0, pinsCount - 1))?.requestFocus() }
                itemsCount > 0 -> runCatching { itemFocusRequesters.firstOrNull()?.requestFocus() }
                else -> runCatching { emptyFirstFocusRequester.requestFocus() }
            }
        } else if (dialogState.pendingRefocusIndex >= 0) {
            val idx = dialogState.pendingRefocusIndex
            dialogState.pendingRefocusIndex = -1
            withFrameNanos { }
            if (itemsCount > 0) {
                runCatching { itemFocusRequesters.getOrNull(idx.coerceIn(0, itemsCount - 1))?.requestFocus() }
            } else {
                runCatching { emptyFirstFocusRequester.requestFocus() }
            }
        }
    }
}

@Composable
private fun MediaSourceTvHeader(hasItems: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.ui_tab_media_source),
            style = MaterialTheme.typography.headlineMedium,
        )
        if (hasItems) {
            Text(
                text = stringResource(R.string.ui_tv_long_press_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MediaSourceBodyContent(
    uiState: MediaSourceUiState,
    resolvedLoadError: String?,
    isTv: Boolean,
    nonTvGridColumns: Int,
    emptyQuickChoices: List<QuickConnectChoice>,
    listState: LazyListState,
    itemFocusRequesters: List<FocusRequester>,
    addCardFocusRequester: FocusRequester,
    dialogState: MediaSourceDialogState,
    onRetry: () -> Unit,
    onOpenBrowser: (providerId: String, itemId: String, initialPath: String?) -> Unit,
) {
    val homeContentFocusRequester = if (isTv) LocalTvHomeContentFocusRequester.current else null
    val hasVisiblePins = uiState.pinnedFolders.isNotEmpty() && uiState.items.isNotEmpty()
    when {
        uiState.loading && uiState.items.isEmpty() -> UvULoadingPlaceholder()
        resolvedLoadError != null && uiState.items.isEmpty() -> UvUErrorPlaceholder(
            message = resolvedLoadError,
            retryButtonModifier = homeContentFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
            onRetry = onRetry,
        )
        uiState.items.isEmpty() -> {
            if (isTv) {
                TvEmptyQuickConnectGrid(
                    choices = emptyQuickChoices,
                    enabled = !uiState.mutationInProgress,
                    firstFocusRequester = homeContentFocusRequester ?: addCardFocusRequester,
                    onOpenQrBridge = { dialogState.showTvQrBridge = true },
                    onSelect = { choice ->
                        dialogState.activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
                    },
                )
            } else {
                PhoneEmptyQuickConnectList(
                    choices = emptyQuickChoices,
                    enabled = !uiState.mutationInProgress,
                    onSelect = { choice ->
                        dialogState.activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
                    },
                )
            }
        }
        isTv -> TvMediaSourceGrid(
            items = uiState.items,
            mutationInProgress = uiState.mutationInProgress,
            itemFocusRequesters = itemFocusRequesters,
            addCardFocusRequester = addCardFocusRequester,
            firstSourceHomeFocusRequester = if (!hasVisiblePins) homeContentFocusRequester else null,
            onOpenBrowser = onOpenBrowser,
            onOpenMenu = { item, index ->
                dialogState.tvActionItem = item
                dialogState.tvActionItemIndex = index
            },
            onOpenAddDialog = { dialogState.showAddKindDialog = true },
        )
        else -> PhoneMediaSourceCollection(
            items = uiState.items,
            columns = nonTvGridColumns,
            listState = listState,
            mutationInProgress = uiState.mutationInProgress,
            onOpenBrowser = onOpenBrowser,
            onEdit = { dialogState.editingItem = it },
            onRequestRemove = { dialogState.pendingRemoveItem = it to -1 },
        )
    }
}

@Composable
private fun TvMediaSourceGrid(
    items: List<MediaSourceEntryItem>,
    mutationInProgress: Boolean,
    itemFocusRequesters: List<FocusRequester>,
    addCardFocusRequester: FocusRequester,
    firstSourceHomeFocusRequester: FocusRequester?,
    onOpenBrowser: (providerId: String, itemId: String, initialPath: String?) -> Unit,
    onOpenMenu: (MediaSourceEntryItem, Int) -> Unit,
    onOpenAddDialog: () -> Unit,
) {
    val uiContext = LocalContext.current
    // TV 10-Foot 3 列大源卡片网格 + 末尾同流「+ 添加媒体源」卡片
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize().focusGroup(),
        contentPadding = PaddingValues(10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        itemsIndexed(items, key = { _, it -> "${it.providerId}:${it.id}" }) { index, item ->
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
                enabled = !mutationInProgress,
                onClick = { onOpenBrowser(item.providerId, item.id, null) },
                onOpenMenu = { onOpenMenu(item, index) },
                modifier = (itemFocusRequesters.getOrNull(index)?.let { Modifier.focusRequester(it) } ?: Modifier)
                    .then(
                        if (index == 0 && firstSourceHomeFocusRequester != null) {
                            Modifier.focusRequester(firstSourceHomeFocusRequester)
                        } else {
                            Modifier
                        },
                    ),
            )
        }
        item(key = "__tv_add_source_card__") {
            TvAddMediaSourceCard(
                enabled = !mutationInProgress,
                onClick = onOpenAddDialog,
                modifier = Modifier.focusRequester(addCardFocusRequester),
            )
        }
    }
}

@Composable
private fun PhoneMediaSourceCollection(
    items: List<MediaSourceEntryItem>,
    columns: Int,
    listState: LazyListState,
    mutationInProgress: Boolean,
    onOpenBrowser: (providerId: String, itemId: String, initialPath: String?) -> Unit,
    onEdit: (MediaSourceEntryItem) -> Unit,
    onRequestRemove: (MediaSourceEntryItem) -> Unit,
) {
    if (columns > 1) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { "${it.providerId}:${it.id}" }) { item ->
                PhoneMediaSourceRowItem(
                    item = item,
                    mutationInProgress = mutationInProgress,
                    onOpenBrowser = onOpenBrowser,
                    onEdit = onEdit,
                    onRequestRemove = onRequestRemove,
                )
            }
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(items, key = { "${it.providerId}:${it.id}" }) { item ->
                PhoneMediaSourceRowItem(
                    item = item,
                    mutationInProgress = mutationInProgress,
                    onOpenBrowser = onOpenBrowser,
                    onEdit = onEdit,
                    onRequestRemove = onRequestRemove,
                )
            }
        }
    }
}

@Composable
private fun PhoneMediaSourceRowItem(
    item: MediaSourceEntryItem,
    mutationInProgress: Boolean,
    onOpenBrowser: (providerId: String, itemId: String, initialPath: String?) -> Unit,
    onEdit: (MediaSourceEntryItem) -> Unit,
    onRequestRemove: (MediaSourceEntryItem) -> Unit,
) {
    val uiContext = LocalContext.current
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
        enabled = !mutationInProgress,
        errorHint = if (item.credentialUnavailable) {
            stringResource(R.string.ui_source_cred_expired_phone)
        } else {
            null
        },
        onClick = { onOpenBrowser(item.providerId, item.id, null) },
        onEdit = if (provider?.supportsEdit(item.id) == true) ({ onEdit(item) }) else null,
        onRemove = { onRequestRemove(item) },
    )
}

@Composable
private fun MediaSourceDialogHost(
    dialogState: MediaSourceDialogState,
    isTv: Boolean,
    buildInfo: AppBuildInfo,
    dialogAddChoices: List<QuickConnectChoice>,
    managedProviders: List<MediaSourceProvider>,
    viewModel: MediaSourceViewModel,
) {
    dialogState.tvActionItem?.let { item ->
        TvSourceActionDialog(
            item = item,
            onDismiss = { dialogState.tvActionItem = null },
            onEdit = {
                dialogState.tvActionItem = null
                dialogState.editingItem = item
            },
            onRequestRemove = {
                val idx = dialogState.tvActionItemIndex
                dialogState.tvActionItem = null
                dialogState.pendingRemoveItem = item to idx
            },
        )
    }

    dialogState.pendingRemoveItem?.let { (item, idx) ->
        val provider = MediaSourceRegistry.find(item.providerId)
        AlertDialog(
            onDismissRequest = { dialogState.pendingRemoveItem = null },
            title = { Text(stringResource(R.string.ui_source_remove_title)) },
            text = { Text(stringResource(R.string.ui_source_remove_body, item.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dialogState.pendingRemoveItem = null
                        if (provider != null) {
                            if (idx >= 0) dialogState.pendingRefocusIndex = idx
                            viewModel.removeItem(provider, item.id, managedProviders)
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_source_confirm_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { dialogState.pendingRemoveItem = null },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }

    if (dialogState.showAddKindDialog) {
        AddMediaSourceKindDialog(
            isTv = isTv,
            choices = dialogAddChoices,
            onDismiss = { dialogState.showAddKindDialog = false },
            onOpenQrBridge = {
                dialogState.showAddKindDialog = false
                dialogState.showTvQrBridge = true
            },
            onSelectChoice = { choice ->
                dialogState.showAddKindDialog = false
                dialogState.activeAddChoice = ActiveAddChoice(choice.provider, choice.choiceId)
            },
        )
    }

    if (dialogState.showTvQrBridge) {
        TvLanQrBridgeDialog(
            buildInfo = buildInfo,
            onDismiss = { dialogState.showTvQrBridge = false },
            onCompleted = { _, _ -> viewModel.refresh(managedProviders, force = true) },
        )
    }

    dialogState.activeAddChoice?.let { pending ->
        pending.provider.AddChoiceFlow(
            choiceId = pending.choiceId,
            onItemsUpdated = { viewModel.refresh(managedProviders, force = true) },
            onDismiss = { dialogState.activeAddChoice = null },
            onError = viewModel::reportError,
        )
    }

    dialogState.pendingUnpinFolder?.let { (pin, idx) ->
        AlertDialog(
            onDismissRequest = { dialogState.pendingUnpinFolder = null },
            title = { Text(stringResource(R.string.ui_source_unpin_title)) },
            text = { Text(stringResource(R.string.ui_source_unpin_body, pin.displayName)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dialogState.pendingUnpinFolder = null
                        if (isTv) dialogState.pendingPinRefocusIndex = idx
                        viewModel.unpinFolder(pin)
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_source_confirm_unpin), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { dialogState.pendingUnpinFolder = null },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }

    dialogState.editingItem?.let { item ->
        MediaSourceRegistry.find(item.providerId)?.EditItemFlow(
            itemId = item.id,
            onItemsUpdated = { viewModel.refresh(managedProviders, force = true) },
            onDismiss = { dialogState.editingItem = null },
            onError = viewModel::reportError,
        )
    }
}

@Composable
private fun TvSourceActionDialog(
    item: MediaSourceEntryItem,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onRequestRemove: () -> Unit,
) {
    val provider = MediaSourceRegistry.find(item.providerId)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = item.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (provider?.supportsEdit(item.id) == true) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(UvUShapes.small)
                            .tvFocusHighlight(shape = UvUShapes.small)
                            .clickable(onClick = onEdit)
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
                        .clickable(onClick = onRequestRemove)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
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
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_close))
            }
        },
    )
}

@Composable
private fun AddMediaSourceKindDialog(
    isTv: Boolean,
    choices: List<QuickConnectChoice>,
    onDismiss: () -> Unit,
    onOpenQrBridge: () -> Unit,
    onSelectChoice: (QuickConnectChoice) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
                            .clickable(onClick = onOpenQrBridge),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text(
                                text = stringResource(R.string.ui_tv_bridge_add_source_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.ui_tv_bridge_add_source_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                choices.forEach { choice ->
                    KindChoiceRow(choice) { onSelectChoice(choice) }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}
