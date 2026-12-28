package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

/** 统一横屏/TV 右侧半透明暗色抽屉宿主（非聚焦 `pointerInput` 遮罩，防 TV 焦点逃逸）。 */
@Composable
internal fun PlayerRightDrawerHost(
    isTv: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    phoneWidthDp: Dp = 340.dp,
    tvWidthDp: Dp = 420.dp,
    content: @Composable () -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    val latestOnClose by rememberUpdatedState(onClose)
    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(overlay.scrim.copy(alpha = 0.45f))
                .pointerInput(Unit) {
                    detectTapGestures { latestOnClose() }
                },
        )
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .then(drawerPanelModifier)
                .fillMaxHeight()
                .width(if (isTv) tvWidthDp else phoneWidthDp)
                .pointerInput(Unit) {
                    detectTapGestures { /* 拦截抽屉内空白点击 */ }
                }
                .focusProperties { left = FocusRequester.Cancel }
                .focusGroup(),
            color = overlay.panelSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.navigationBars)
                            .union(WindowInsets.displayCutout),
                    ),
            ) {
                content()
            }
        }
    }
}

/**
 * 右侧扩展抽屉容器：由外层 [PlayerGlobalOverlays] 的单层 `UvUPlayerOverlayTheme` 提供暗色语义主题，
 * 避免重复嵌套主题；背景点击遮罩使用 `pointerInput` 防止 TV 焦点逃逸。
 */
@Composable
internal fun TvExtensionSideDrawerHost(
    isTv: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    val drawerFocusRequester = remember { FocusRequester() }
    val latestOnClose by rememberUpdatedState(onClose)
    LaunchedEffect(Unit) {
        withFrameNanos { }
        withFrameNanos { }
        runCatching { drawerFocusRequester.requestFocus() }
    }
    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(overlay.scrim.copy(alpha = 0.45f))
                .pointerInput(Unit) { detectTapGestures { latestOnClose() } },
        )
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .then(drawerPanelModifier)
                .fillMaxHeight()
                .widthIn(min = if (isTv) 360.dp else 300.dp, max = if (isTv) 480.dp else 380.dp)
                .pointerInput(Unit) { detectTapGestures { /* 拦截抽屉内部空白点击 */ } }
                .focusProperties { left = FocusRequester.Cancel }
                .focusRequester(drawerFocusRequester)
                .focusGroup(),
            color = overlay.panelSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.statusBars.union(WindowInsets.navigationBars).union(WindowInsets.displayCutout),
                    ),
            ) {
                content()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackQueueSheet(
    queue: PlaybackQueue,
    endBehavior: PlaybackEndBehavior,
    onEndBehaviorChange: (PlaybackEndBehavior) -> Unit,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val spacing = UvUDesignTokens.spacing
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = queue.currentIndex.coerceAtLeast(0))
    val activeItemFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv, queue.currentIndex) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { activeItemFocusRequester.requestFocus() }
        }
    }

    val queueBody: @Composable (Modifier) -> Unit = { contentModifier ->
        Column(modifier = contentModifier) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.player_queue_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                PlaybackEndBehaviorCycleChip(
                    endBehavior = endBehavior,
                    onCycle = { onEndBehaviorChange(endBehavior.nextMode()) },
                )
                Text(
                    stringResource(R.string.player_queue_progress, queue.currentIndex + 1, queue.items.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            HorizontalDivider()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f).focusGroup(),
                contentPadding = PaddingValues(vertical = spacing.sm),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(queue.items, key = { index, item -> item.mediaKey ?: "${item.url.hashCode()}:$index" }) { index, item ->
                    val selected = index == queue.currentIndex
                    val displayTitle = remember(item.title) { cleanMediaDisplayTitle(item.title) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (selected) Modifier.focusRequester(activeItemFocusRequester) else Modifier)
                            .tvFocusHighlight()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            )
                            .clickable { onSelect(index) }
                            .padding(horizontal = spacing.md, vertical = spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            (index + 1).toString(),
                            modifier = Modifier.width(34.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = displayTitle,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        if (selected) {
                            Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.player_cd_now_playing))
                        }
                    }
                }
            }
        }
    }

    if (useRightDrawer) {
        PlayerRightDrawerHost(
            isTv = isTv,
            onClose = onDismiss,
            drawerPanelModifier = modifier,
        ) {
            queueBody(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp))
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val sheetHeight = (rememberWindowContainerHeightDp() * 0.80f).coerceAtLeast(240.dp)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            dragHandle = null,
            sheetGesturesEnabled = false,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            queueBody(
                Modifier
                    .fillMaxWidth()
                    .height(sheetHeight)
                    .padding(horizontal = spacing.lg, vertical = spacing.md),
            )
        }
    }
}

private fun PlaybackEndBehavior.icon(): ImageVector = when (this) {
    PlaybackEndBehavior.AUTO_NEXT -> Icons.AutoMirrored.Filled.PlaylistPlay
    PlaybackEndBehavior.LOOP_LIST -> Icons.Filled.Repeat
    PlaybackEndBehavior.REPEAT_ONE -> Icons.Filled.RepeatOne
    PlaybackEndBehavior.SHUFFLE -> Icons.Filled.Shuffle
    PlaybackEndBehavior.PAUSE -> Icons.Filled.PauseCircleOutline
}

@Composable
private fun PlaybackEndBehaviorCycleChip(
    endBehavior: PlaybackEndBehavior,
    onCycle: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = Modifier
            .tvFocusHighlight(shape = shape)
            .clip(shape)
            .clickable(onClick = onCycle),
        shape = shape,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = endBehavior.icon(),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(endBehavior.labelRes),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
            )
        }
    }
}
