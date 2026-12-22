package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Comment
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvURadioRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.components.cleanMediaDisplayTitle
import io.github.beingnoability.uvuplayer.ui.components.cleanPlayerOverlayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

internal enum class PlayerPresentation { PORTRAIT_COMPANION, FULLSCREEN }

internal enum class PlayerGestureIntent { TAP, DOUBLE_TAP, HORIZONTAL_DRAG, VERTICAL_DRAG, LONG_PRESS }

internal enum class PlayerGestureOwner { SINGLE, TRANSFORM }

internal fun resolvePlayerGestureOwner(
    current: PlayerGestureOwner,
    pressedPointerCount: Int,
): PlayerGestureOwner = when {
    current == PlayerGestureOwner.TRANSFORM -> PlayerGestureOwner.TRANSFORM
    pressedPointerCount >= 2 -> PlayerGestureOwner.TRANSFORM
    else -> PlayerGestureOwner.SINGLE
}

internal fun shouldHidePlayerControls(
    timeoutGeneration: Long,
    currentGeneration: Long,
    gestureActive: Boolean,
): Boolean = timeoutGeneration == currentGeneration && !gestureActive

internal fun resolvePlayerPresentation(
    hasPortraitCompanion: Boolean,
    fullscreenRequested: Boolean,
    isPortraitOrientation: Boolean,
    isTv: Boolean,
): PlayerPresentation = if (!isTv && hasPortraitCompanion && !fullscreenRequested && isPortraitOrientation) {
    PlayerPresentation.PORTRAIT_COMPANION
} else {
    PlayerPresentation.FULLSCREEN
}

internal fun shouldBlockPlayerGesture(
    presentation: PlayerPresentation,
    intent: PlayerGestureIntent,
    isPortraitOrientation: Boolean,
    downY: Float,
    height: Float,
    topDeadZone: Float,
    bottomDeadZone: Float,
): Boolean {
    if (
        presentation != PlayerPresentation.FULLSCREEN ||
        intent != PlayerGestureIntent.VERTICAL_DRAG ||
        isPortraitOrientation ||
        height <= 0f
    ) return false
    return downY < topDeadZone || downY > height - bottomDeadZone
}

internal fun resolvePlaybackRecordTitle(
    playTitle: String,
    playUrl: String,
): String = playTitle.ifBlank { playUrl.substringBefore('?').substringAfterLast('/') }

internal fun shouldEnablePlayerPredictiveBack(
    isTv: Boolean,
    hasAnyModal: Boolean,
    isScreenLocked: Boolean = false,
): Boolean = !isTv && !hasAnyModal && !isScreenLocked

internal fun resolveSelectedPortraitCompanionExtId(
    selectedId: String?,
    activeCompanionExtIds: List<String>,
): String? = selectedId?.takeIf { it in activeCompanionExtIds } ?: activeCompanionExtIds.firstOrNull()

internal data class ControlBarActionSlotItem(
    val extensionId: String,
    val action: ExtensionControlAction,
)

internal data class ControlBarActionPartition(
    val visibleActions: List<ControlBarActionSlotItem>,
    val overflowActions: List<ControlBarActionSlotItem>,
)

internal fun computeControlBarMaxExtensionSlots(
    availableWidthDp: Float,
    reservedWidthDp: Float,
    maxCap: Int,
    slotWidthDp: Float = 48f,
): Int {
    if (maxCap <= 0) return 0
    val remaining = (availableWidthDp - reservedWidthDp).coerceAtLeast(0f)
    return (remaining / slotWidthDp).toInt().coerceIn(1, maxCap)
}

internal fun filterControlBarActionsForPresentation(
    actions: List<ControlBarActionSlotItem>,
    presentation: PlayerPresentation,
    portraitCompanionExtIds: Set<String>,
): List<ControlBarActionSlotItem> {
    if (presentation != PlayerPresentation.PORTRAIT_COMPANION) return actions
    return actions.filterNot { item ->
        item.action.opensSideDrawer && item.extensionId in portraitCompanionExtIds
    }
}

internal fun partitionControlBarActions(
    actions: List<ControlBarActionSlotItem>,
    maxSlots: Int,
): ControlBarActionPartition {
    if (maxSlots <= 0) return ControlBarActionPartition(emptyList(), actions)
    if (actions.size <= maxSlots) return ControlBarActionPartition(actions, emptyList())
    val directCount = (maxSlots - 1).coerceAtLeast(0)
    return ControlBarActionPartition(
        visibleActions = actions.take(directCount),
        overflowActions = actions.drop(directCount),
    )
}

internal fun extensionActionIconVector(icon: ExtensionActionIcon): ImageVector = when (icon) {
    ExtensionActionIcon.SUBTITLES -> Icons.Filled.Subtitles
    ExtensionActionIcon.DANMAKU -> Icons.Rounded.ChatBubbleOutline
    ExtensionActionIcon.TUNE -> Icons.Filled.Tune
    ExtensionActionIcon.COMMENT -> Icons.AutoMirrored.Filled.Comment
    ExtensionActionIcon.EXTENSION -> Icons.Filled.Extension
}

@Composable
internal fun ExtensionControlActionsRow(
    actions: List<ControlBarActionSlotItem>,
    maxSlots: Int,
    isTv: Boolean,
    onTriggerAction: (ControlBarActionSlotItem) -> Unit,
    onMenuExpandedChange: (Boolean) -> Unit = {},
) {
    val overlay = UvUDesignTokens.overlay
    val inactiveTint = overlay.secondaryContent.copy(alpha = 0.55f)
    val partition = remember(actions, maxSlots) {
        partitionControlBarActions(actions, maxSlots)
    }
    var overflowExpanded by remember { mutableStateOf(false) }
    val latestOnMenuExpandedChange by rememberUpdatedState(onMenuExpandedChange)
    val buttonModifier = if (isTv) Modifier.size(48.dp).tvFocusHighlight() else Modifier.tvFocusHighlight()

    LaunchedEffect(partition.overflowActions.isEmpty()) {
        if (partition.overflowActions.isEmpty() && overflowExpanded) {
            overflowExpanded = false
            latestOnMenuExpandedChange(false)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            overflowExpanded = false
            latestOnMenuExpandedChange(false)
        }
    }

    partition.visibleActions.forEach { item ->
        val action = item.action
        IconButton(
            onClick = { onTriggerAction(item) },
            enabled = action.enabled,
            modifier = buttonModifier,
        ) {
            Icon(
                extensionActionIconVector(action.icon),
                contentDescription = action.label,
                tint = when {
                    !action.enabled -> inactiveTint
                    action.highlighted -> MaterialTheme.colorScheme.tertiary
                    action.active -> overlay.primaryContent
                    else -> inactiveTint
                },
            )
        }
    }

    if (partition.overflowActions.isNotEmpty()) {
        Box {
            IconButton(
                onClick = {
                    overflowExpanded = true
                    onMenuExpandedChange(true)
                },
                modifier = buttonModifier,
            ) {
                Icon(Icons.Filled.MoreVert, contentDescription = "更多扩展操作", tint = overlay.primaryContent)
            }
            DropdownMenu(
                expanded = overflowExpanded,
                onDismissRequest = {
                    overflowExpanded = false
                    onMenuExpandedChange(false)
                },
            ) {
                partition.overflowActions.forEach { item ->
                    val action = item.action
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        enabled = action.enabled,
                        leadingIcon = {
                            Icon(
                                extensionActionIconVector(action.icon),
                                contentDescription = null,
                                tint = if (action.highlighted) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        },
                        trailingIcon = if (action.active) {
                            { Icon(Icons.Filled.Check, contentDescription = null) }
                        } else null,
                        onClick = {
                            overflowExpanded = false
                            onMenuExpandedChange(false)
                            onTriggerAction(item)
                        },
                    )
                }
            }
        }
    }
}

@Immutable
internal data class PlayerTopBarFocusModifiers(
    val back: Modifier = Modifier,
    val episodeQueue: Modifier = Modifier,
    val screenshot: Modifier = Modifier,
    val settings: Modifier = Modifier,
    val info: Modifier = Modifier,
)

/**
 * 手机播放器顶栏：
 * - 平滑纵向影院渐变（替代硬边色块）；
 * - 清洗视频扩展名标题；
 * - 低频「截取视频画面」与「技术信息」收入右侧「更多 (MoreVert)」溢出菜单。
 */
@Composable
internal fun PlayerTopBar(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    modifier: Modifier = Modifier,
    showEpisodeQueueInTopBar: Boolean = uiModel.isTv,
    focusModifiers: PlayerTopBarFocusModifiers = PlayerTopBarFocusModifiers(),
) {
    val spacing = UvUDesignTokens.spacing
    val overlay = UvUDesignTokens.overlay
    val isTv = uiModel.isTv
    val compactPortrait = uiModel.isPortraitCompanion

    val containerModifier = if (isTv) {
        modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(overlay.scrim.copy(alpha = 0.84f), Color.Transparent),
                ),
            )
            .padding(horizontal = spacing.tvOverscanHorizontal, vertical = spacing.tvOverscanVertical)
    } else {
        val insetsModifier = if (compactPortrait) {
            Modifier
        } else {
            Modifier.windowInsetsPadding(
                WindowInsets.statusBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
        }
        modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xBA000000), Color(0x4A000000), Color.Transparent),
                ),
            )
            .then(insetsModifier)
            .padding(horizontal = if (compactPortrait) spacing.xs else spacing.sm, vertical = 4.dp)
    }

    val buttonSizeModifier = if (isTv) Modifier.size(48.dp) else Modifier
    val cleanTitle = remember(uiModel.playTitle, uiModel.mediaInfo?.title) {
        cleanPlayerOverlayTitle(uiModel.playTitle.ifBlank { uiModel.mediaInfo?.title ?: "播放中" })
    }

    BoxWithConstraints(modifier = containerModifier) {
        val maxExtensionSlots = if (isTv) {
            val builtInCount = if (showEpisodeQueueInTopBar && callbacks.onOpenEpisodeQueue != null) 4 else 3
            val reservedWidthDp = 48f * builtInCount + 8f * (builtInCount + 2) + 120f
            computeControlBarMaxExtensionSlots(
                availableWidthDp = maxWidth.value,
                reservedWidthDp = reservedWidthDp,
                maxCap = 4,
                slotWidthDp = 56f,
            )
        } else {
            // Back + Settings + More = 3 built-in buttons (截图/技术信息已迁入 More 菜单)
            val reservedWidthDp = 48f * 3 + (if (compactPortrait) 8f else 16f) + 88f
            computeControlBarMaxExtensionSlots(
                availableWidthDp = maxWidth.value,
                reservedWidthDp = reservedWidthDp,
                maxCap = if (compactPortrait) 2 else 3,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (isTv) Arrangement.spacedBy(spacing.sm) else Arrangement.Start,
        ) {
            IconButton(
                onClick = callbacks.onBack,
                modifier = buttonSizeModifier.then(focusModifiers.back).tvFocusHighlight(),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = overlay.primaryContent)
            }
            Text(
                text = cleanTitle,
                color = overlay.primaryContent,
                style = if (isTv) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                fontWeight = if (isTv) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .widthIn(min = if (isTv) 120.dp else 88.dp)
                    .basicMarquee()
                    .padding(horizontal = if (isTv) spacing.sm else 0.dp)
                    .padding(start = if (isTv) 0.dp else spacing.sm),
            )
            if (uiModel.visibleExtensionActions.isNotEmpty()) {
                ExtensionControlActionsRow(
                    actions = uiModel.visibleExtensionActions,
                    maxSlots = maxExtensionSlots,
                    isTv = isTv,
                    onTriggerAction = callbacks.onTriggerExtensionAction,
                    onMenuExpandedChange = callbacks.onExtensionMenuExpandedChange,
                )
            }
            if (showEpisodeQueueInTopBar) {
                callbacks.onOpenEpisodeQueue?.let { openQueue ->
                    IconButton(
                        onClick = openQueue,
                        modifier = buttonSizeModifier.then(focusModifiers.episodeQueue).tvFocusHighlight(),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = "选集",
                            tint = overlay.primaryContent,
                        )
                    }
                }
            }
            IconButton(
                onClick = callbacks.onOpenSettings,
                modifier = buttonSizeModifier.then(focusModifiers.settings).tvFocusHighlight(),
            ) {
                Icon(Icons.Filled.Settings, contentDescription = "播放设置", tint = overlay.primaryContent)
            }
            IconButton(
                onClick = callbacks.onOpenMoreActions,
                modifier = buttonSizeModifier.then(focusModifiers.info).tvFocusHighlight(),
            ) {
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = "更多",
                    tint = if (uiModel.showInfoPanel) MaterialTheme.colorScheme.primary else overlay.primaryContent,
                )
            }
        }
    }
}

@Composable
internal fun PlayerControls(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    positionFlow: StateFlow<Long>,
    modifier: Modifier = Modifier,
    interactive: Boolean = uiModel.showControls,
) {
    val spacing = UvUDesignTokens.spacing
    val compactPortrait = uiModel.isPortraitCompanion
    val currentOnInteraction by rememberUpdatedState { callbacks.onRenewControlsDeadline(false) }

    Box(
        modifier = modifier.then(
            // 退场淡出期间不挂触摸监听，避免拦截底层视频表面点击
            if (interactive) {
                Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.any { it.pressed && !it.previousPressed }) {
                                currentOnInteraction()
                            }
                        }
                    }
                }
            } else {
                Modifier
            },
        ),
    ) {
        val bottomBarInsetsModifier = if (compactPortrait) {
            Modifier
        } else {
            Modifier.windowInsetsPadding(
                WindowInsets.navigationBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
            )
        }

        PlayerTopBar(
            uiModel = uiModel,
            callbacks = callbacks,
            showEpisodeQueueInTopBar = false,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        if (!uiModel.isTv && !compactPortrait) {
            // 手机全屏左侧防误触锁屏按钮
            Surface(
                color = UvUDesignTokens.overlay.chipSurface,
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .windowInsetsPadding(
                        WindowInsets.displayCutout.only(WindowInsetsSides.Start),
                    )
                    .padding(start = 14.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = callbacks.onToggleScreenLock),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.LockOpen,
                        contentDescription = "锁定屏幕",
                        tint = UvUDesignTokens.overlay.primaryContent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        if (!uiModel.isTv && abs(uiModel.activeVideoZoom - 1f) > 0.05f) {
            Surface(
                color = UvUDesignTokens.overlay.chipSurface,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .then(bottomBarInsetsModifier)
                    .padding(bottom = if (compactPortrait) 84.dp else 94.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(onClick = callbacks.onResetPinchZoom),
            ) {
                Text(
                    text = "重置缩放 (${"%.1fx".format(uiModel.activeVideoZoom)})",
                    color = UvUDesignTokens.overlay.primaryContent,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        PlaybackBottomBar(
            positionFlow = positionFlow,
            durationMs = uiModel.state.durationMs,
            paused = uiModel.state.paused,
            buffering = uiModel.state.buffering,
            currentSpeed = uiModel.state.rate,
            hasEpisodeQueue = uiModel.hasEpisodeQueue,
            hasPreviousEpisode = uiModel.hasPreviousEpisode,
            hasNextEpisode = uiModel.hasNextEpisode,
            queueIndex = uiModel.queueIndex,
            queueSize = uiModel.queueSize,
            onPlayPause = callbacks.onPlayPause,
            onPreviousEpisode = callbacks.onPreviousEpisode,
            onNextEpisode = callbacks.onNextEpisode,
            onOpenSpeed = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SPEED) },
            onOpenSubtitles = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SUBTITLE) },
            onToggleFullscreen = callbacks.onToggleFullscreen,
            onOpenEpisodeQueue = callbacks.onOpenEpisodeQueue,
            isFullscreen = uiModel.portraitFullscreenRequested,
            compactPortrait = compactPortrait,
            onSeek = callbacks.onSeek,
            onSeekStarted = { callbacks.onSliderDraggingChange(true) },
            onSeekFinished = {
                callbacks.onSliderDraggingChange(false)
                callbacks.onRenewControlsDeadline(false)
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0x52000000), Color(0xC8000000)),
                    ),
                )
                .then(bottomBarInsetsModifier)
                .padding(horizontal = if (compactPortrait) spacing.xs else spacing.sm, vertical = 2.dp)
                .focusGroup(),
        )
    }
}

@Composable
internal fun PlaybackBottomBar(
    positionFlow: StateFlow<Long>,
    durationMs: Long,
    paused: Boolean,
    buffering: Boolean,
    currentSpeed: Float = 1f,
    hasEpisodeQueue: Boolean = false,
    hasPreviousEpisode: Boolean = false,
    hasNextEpisode: Boolean = false,
    queueIndex: Int = -1,
    queueSize: Int = 0,
    onPlayPause: () -> Unit,
    onPreviousEpisode: (() -> Unit)? = null,
    onNextEpisode: (() -> Unit)? = null,
    onOpenSpeed: (() -> Unit)? = null,
    onOpenSubtitles: (() -> Unit)? = null,
    onToggleFullscreen: (() -> Unit)?,
    onOpenEpisodeQueue: (() -> Unit)?,
    isFullscreen: Boolean,
    compactPortrait: Boolean,
    onSeek: (Long) -> Unit,
    onSeekStarted: () -> Unit,
    onSeekFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val duration = durationMs.coerceAtLeast(1)
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    var sliderDragging by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(0f) }
    var pendingSeekMs by remember { mutableLongStateOf(-1L) }
    var seekFromMs by remember { mutableLongStateOf(0L) }
    val displayPos = when {
        sliderDragging -> (sliderValue * duration).toLong()
        pendingSeekMs >= 0 -> pendingSeekMs
        else -> positionMs
    }
    val displayedValue = (displayPos.toFloat() / duration).coerceIn(0f, 1f)
    val onSliderValueChange: (Float) -> Unit = { ratio ->
        if (!sliderDragging) {
            sliderDragging = true
            onSeekStarted()
        }
        sliderValue = ratio
    }
    val onSliderValueChangeFinished: () -> Unit = {
        val target = (sliderValue * duration).toLong()
        seekFromMs = positionMs
        onSeek(target)
        pendingSeekMs = target
        sliderDragging = false
        onSeekFinished()
    }

    LaunchedEffect(positionMs, pendingSeekMs) {
        if (pendingSeekMs >= 0) {
            val moved = abs(positionMs - seekFromMs) > 500
            val nearTarget = abs(positionMs - pendingSeekMs) < 2000
            if (moved && nearTarget) pendingSeekMs = -1L
        }
    }

    val sliderHeight = if (compactPortrait) 28.dp else 32.dp
    val actionBtnSize = if (compactPortrait) 38.dp else 42.dp
    val showEpisodeNav = hasEpisodeQueue && onPreviousEpisode != null && onNextEpisode != null

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // 上层：全宽紧凑进度条（在竖屏压缩触控外扩盒至 28dp，严控双层总高 ~72dp）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = formatTimeMs(displayPos),
                color = overlay.primaryContent,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(start = 4.dp),
            )
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                CompactPlaybackSlider(
                    value = displayedValue,
                    onValueChange = onSliderValueChange,
                    onValueChangeFinished = onSliderValueChangeFinished,
                    modifier = Modifier
                        .weight(1f)
                        .height(sliderHeight),
                )
            }
            Text(
                text = formatTimeMs(durationMs),
                color = overlay.secondaryContent,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(end = 4.dp),
            )
        }

        // 下层：左组 [上集][播停][下集]，右组 [倍速][选集][横屏字幕][全屏/退出全屏]
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier.fillMaxWidth().height(if (compactPortrait) 40.dp else 44.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (showEpisodeNav) {
                        IconButton(
                            onClick = onPreviousEpisode,
                            modifier = Modifier.size(actionBtnSize).tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipPrevious,
                                contentDescription = "上一集",
                                tint = if (hasPreviousEpisode) {
                                    overlay.primaryContent
                                } else {
                                    overlay.secondaryContent.copy(alpha = 0.42f)
                                },
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    IconButton(
                        onClick = onPlayPause,
                        // 缓冲期仍可点击暂停/恢复；仅 buffering && !paused 时显示转圈
                        enabled = true,
                        modifier = Modifier.size(actionBtnSize).tvFocusHighlight(),
                    ) {
                        if (buffering && !paused) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = overlay.primaryContent,
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                contentDescription = if (paused) "播放" else "暂停",
                                tint = overlay.primaryContent,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    if (showEpisodeNav) {
                        IconButton(
                            onClick = onNextEpisode,
                            modifier = Modifier.size(actionBtnSize).tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = "下一集",
                                tint = if (hasNextEpisode) {
                                    overlay.primaryContent
                                } else {
                                    overlay.secondaryContent.copy(alpha = 0.42f)
                                },
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compactPortrait) 4.dp else 6.dp),
                ) {
                    onOpenSpeed?.let { openSpeed ->
                        Surface(
                            color = if (abs(currentSpeed - 1f) > 0.01f) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                            } else {
                                overlay.chipSurface
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .tvFocusHighlight(shape = RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(onClick = openSpeed),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (abs(currentSpeed - 1f) > 0.01f) formatSpeed(currentSpeed) else "倍速",
                                    color = if (abs(currentSpeed - 1f) > 0.01f) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        overlay.primaryContent
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                    onOpenEpisodeQueue?.let { openQueue ->
                        val queueText = if (queueIndex >= 0 && queueSize > 1) {
                            "选集 ${queueIndex + 1}/$queueSize"
                        } else {
                            "选集"
                        }
                        Surface(
                            color = overlay.chipSurface,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .tvFocusHighlight(shape = RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(onClick = openQueue),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = queueText,
                                    color = overlay.primaryContent,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                    if (!compactPortrait && onOpenSubtitles != null) {
                        Surface(
                            color = overlay.chipSurface,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .tvFocusHighlight(shape = RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(onClick = onOpenSubtitles),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "字幕",
                                    color = overlay.primaryContent,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                    onToggleFullscreen?.let { toggle ->
                        IconButton(
                            onClick = toggle,
                            modifier = Modifier.size(actionBtnSize).tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = if (isFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                                contentDescription = if (isFullscreen) "退出全屏" else "全屏播放",
                                tint = overlay.primaryContent,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun CompactPlaybackSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val sliderColors = SliderDefaults.colors(
        activeTrackColor = overlay.primaryContent,
        inactiveTrackColor = overlay.primaryContent.copy(alpha = 0.35f),
    )
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        colors = sliderColors,
        thumb = {
            Box(
                modifier = Modifier.size(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(12.dp).background(overlay.primaryContent, CircleShape))
            }
        },
        track = { sliderState ->
            Box(
                modifier = Modifier.fillMaxWidth().height(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                SliderDefaults.Track(
                    sliderState = sliderState,
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    enabled = true,
                    colors = sliderColors,
                    drawStopIndicator = null,
                    thumbTrackGapSize = 0.dp,
                    trackInsideCornerSize = 1.dp,
                )
            }
        },
    )
}

@Composable
internal fun PlaybackTimeText(positionSeconds: Long, durationSeconds: Long, compact: Boolean = false) {
    Text(
        text = "${formatTimeMs(positionSeconds * 1000)} / ${formatTimeMs(durationSeconds * 1000)}",
        color = UvUDesignTokens.overlay.primaryContent,
        style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
        maxLines = 1,
        modifier = Modifier.padding(horizontal = 6.dp),
    )
}

/** 统一横屏/TV 右侧半透明暗色抽屉宿主（非聚焦 `pointerInput` 遮罩，防 TV 焦点逃逸）。 */
@Composable
internal fun PlayerRightDrawerHost(
    isTv: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    phoneWidthDp: androidx.compose.ui.unit.Dp = 340.dp,
    tvWidthDp: androidx.compose.ui.unit.Dp = 420.dp,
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
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "选集",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.focusGroup()) {
                    PlaybackEndBehavior.entries.forEach { behavior ->
                        val selected = endBehavior == behavior
                        Surface(
                            modifier = Modifier
                                .tvFocusHighlight()
                                .clickable { onEndBehaviorChange(behavior) },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                        ) {
                            Text(
                                behavior.label,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            }
            Text(
                "第 ${queue.currentIndex + 1} / ${queue.items.size} 集",
                modifier = Modifier.padding(bottom = 6.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                                if (selected) MaterialTheme.colorScheme.secondaryContainer
                                else Color.Transparent,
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
                        if (selected) Icon(Icons.Filled.Check, contentDescription = "当前播放")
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
        val windowHeightDp = rememberWindowContainerHeightDp()
        val sheetHeight = (windowHeightDp * 0.80f).coerceAtLeast(240.dp)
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

@Composable
internal fun TechInfoPanel(
    mediaInfo: MediaInfo,
    state: PlayerState,
    systemVolumePct: Int,
    engine: PlaybackEngine,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val overlay = UvUDesignTokens.overlay
    var liveStats by remember { mutableStateOf(io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats()) }
    val closeFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { closeFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(engine) {
        while (true) {
            liveStats = runCatching { engine.readLiveStats() }.getOrDefault(liveStats)
            delay(1000)
        }
    }
    PlayerRightDrawerHost(
        isTv = isTv,
        onClose = onClose,
        phoneWidthDp = 300.dp,
        tvWidthDp = 400.dp,
        modifier = modifier,
        drawerPanelModifier = drawerPanelModifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(if (isTv) 18.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "技术信息",
                    color = overlay.primaryContent,
                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Box(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.focusRequester(closeFocusRequester).tvFocusHighlight(),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭", tint = overlay.primaryContent)
                }
            }
            InfoGroup("视频", isTv) {
                InfoRow("内核", mediaInfo.engineKind.displayName, isTv)
                InfoRow("编码", mediaInfo.videoCodec, isTv)
                InfoRow("分辨率", "${mediaInfo.width}x${mediaInfo.height}", isTv)
                val fpsVal = liveStats.fps ?: mediaInfo.fps
                if (fpsVal > 0.0) InfoRow("帧率", "%.2f".format(fpsVal), isTv)
                if (mediaInfo.videoBitrate > 0) InfoRow("码率", "${mediaInfo.videoBitrate / 1000} kbps", isTv)
                liveStats.droppedFrames?.let { if (it > 0) InfoRow("掉帧", "$it", isTv) }
                if (mediaInfo.rotation != 0) InfoRow("旋转", "${mediaInfo.rotation}°", isTv)
                mediaInfo.hdrInfo?.let { InfoRow("HDR", it.displayBadgeLabel, isTv) }
            }
            InfoGroup("音频", isTv) {
                InfoRow("编码", mediaInfo.audioCodec, isTv)
                if (mediaInfo.audioSampleRate > 0) InfoRow("采样率", "${mediaInfo.audioSampleRate} Hz", isTv)
                if (mediaInfo.audioChannels > 0) InfoRow("声道", "${mediaInfo.audioChannels}", isTv)
                if (mediaInfo.audioBitrate > 0) InfoRow("码率", "${mediaInfo.audioBitrate / 1000} kbps", isTv)
                InfoRow("直通", if (mediaInfo.audioPassthroughActive) "HDMI 直通" else "PCM 解码", isTv)
            }
            InfoGroup("解码", isTv) {
                InfoRow("解码器", mediaInfo.decoderName ?: mediaInfo.hwdecCurrent ?: "—", isTv)
                InfoRow("模式", if (mediaInfo.isHardwareDecoded) "硬件加速" else "软件解码", isTv)
            }
            InfoGroup("渲染", isTv) {
                InfoRow("渲染器", mediaInfo.vo ?: "—", isTv)
                InfoRow("图形API", mediaInfo.gpuApi ?: "—", isTv)
                liveStats.cacheSeconds?.let { InfoRow("缓冲", "%.1f s".format(it), isTv) }
            }
            InfoGroup("状态", isTv) {
                InfoRow("速度", "${state.rate}x", isTv)
                InfoRow("音量", "$systemVolumePct%", isTv)
            }
        }
    }
}

@Composable
private fun InfoGroup(title: String, isTv: Boolean, content: @Composable () -> Unit) {
    val groupModifier = if (isTv) {
        Modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .focusable()
            .padding(horizontal = 8.dp, vertical = 6.dp)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(modifier = groupModifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            title,
            color = MaterialTheme.colorScheme.primary,
            style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
        )
        content()
    }
}

/**
 * 自适应「更多操作」抽屉：
 * - TV 与横屏手机使用右侧抽屉（`PlayerRightDrawerHost`）；
 * - 手机竖屏使用原生 `ModalBottomSheet`（与播放设置/选集保持统一交互）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerMoreActionsDrawer(
    uiModel: PlayerControlsUiModel,
    overflowExtensionActions: List<ControlBarActionSlotItem>,
    onTriggerExtensionAction: (ControlBarActionSlotItem) -> Unit,
    onSelectAspectMode: (VideoAspectMode) -> Unit,
    onSeekToChapter: (ChapterInfo) -> Unit,
    onCaptureScreenshot: () -> Unit,
    onToggleInfo: () -> Unit,
    onDismiss: () -> Unit,
    isTv: Boolean,
    modifier: Modifier = Modifier,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val firstFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    val drawerBody: @Composable (Modifier) -> Unit = { contentModifier ->
        Column(modifier = contentModifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("更多操作", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (useRightDrawer) {
                    IconButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Close, contentDescription = "关闭")
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = useRightDrawer).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (overflowExtensionActions.isNotEmpty()) {
                    item(key = "more-ext-header") {
                        Text(
                            "扩展操作",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    itemsIndexed(
                        overflowExtensionActions,
                        key = { _, s -> "more-ext-${s.extensionId}-${s.action.actionId}" },
                    ) { idx, slot ->
                        val action = slot.action
                        MoreDrawerActionRow(
                            icon = extensionActionIconVector(action.icon),
                            label = action.label,
                            enabled = action.enabled,
                            highlighted = action.highlighted,
                            modifier = if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier,
                            onClick = {
                                onDismiss()
                                onTriggerExtensionAction(slot)
                            },
                        )
                    }
                    item(key = "more-ext-div") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
                }

                item(key = "more-aspect-header") {
                    Text(
                        "画面比例",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item(key = "more-aspect-row") {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VideoAspectMode.entries.forEachIndexed { idx, mode ->
                            val selected = uiModel.videoAspectMode == mode
                            val reqMod = if (overflowExtensionActions.isEmpty() && idx == 0) {
                                Modifier.focusRequester(firstFocusRequester)
                            } else {
                                Modifier
                            }
                            Surface(
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                shape = UvUShapes.small,
                                border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                                modifier = reqMod
                                    .weight(1f)
                                    .height(40.dp)
                                    .tvFocusHighlight(shape = UvUShapes.small)
                                    .clip(UvUShapes.small)
                                    .clickable { onSelectAspectMode(mode) },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = mode.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "more-actions-div") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
                item(key = "more-screenshot") {
                    MoreDrawerActionRow(
                        icon = Icons.Filled.PhotoCamera,
                        label = if (uiModel.screenshotInProgress) "正在截取视频画面..." else "截取视频画面",
                        enabled = uiModel.screenshotEnabled && !uiModel.screenshotInProgress,
                        onClick = {
                            onDismiss()
                            onCaptureScreenshot()
                        },
                    )
                }
                item(key = "more-techinfo") {
                    MoreDrawerActionRow(
                        icon = Icons.Filled.Info,
                        label = if (uiModel.showInfoPanel) "隐藏技术信息" else "技术信息",
                        enabled = uiModel.mediaInfo != null || uiModel.showInfoPanel,
                        highlighted = uiModel.showInfoPanel,
                        onClick = {
                            onDismiss()
                            onToggleInfo()
                        },
                    )
                }

                if (uiModel.chapters.isNotEmpty()) {
                    item(key = "more-chapters-header") {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        Text(
                            "章节列表 (${uiModel.chapters.size})",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(uiModel.chapters, key = { "chapter-${it.index}" }) { chapter ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(UvUShapes.small)
                                .tvFocusHighlight(shape = UvUShapes.small)
                                .clickable {
                                    onDismiss()
                                    onSeekToChapter(chapter)
                                }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = formatTimeMs(chapter.timeMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = chapter.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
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
            phoneWidthDp = 320.dp,
            tvWidthDp = 420.dp,
            drawerPanelModifier = modifier,
        ) {
            drawerBody(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp))
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val maxSheetHeight = (rememberWindowContainerHeightDp() * 0.72f).coerceAtLeast(240.dp)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            dragHandle = { BottomSheetDefaults.DragHandle() },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            drawerBody(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun MoreDrawerActionRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        highlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
        Text(
            text = label,
            color = contentColor,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 手机防误触锁屏态悬浮解锁胶囊（支持点击解锁，锁屏期间系统返回仅唤出此胶囊）。 */
@Composable
internal fun BoxScope.ScreenLockOverlay(
    showUnlockPill: Boolean,
    onUnlock: () -> Unit,
) {
    if (!showUnlockPill) return
    Surface(
        color = UvUDesignTokens.overlay.chipSurface,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .align(Alignment.CenterStart)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
            .padding(start = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onUnlock),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = "点击解锁",
                tint = UvUDesignTokens.overlay.primaryContent,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "点击解锁",
                color = UvUDesignTokens.overlay.primaryContent,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String?, isTv: Boolean) {
    val overlay = UvUDesignTokens.overlay
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            label,
            color = overlay.secondaryContent,
            style = if (isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
        )
        Text(
            value ?: "—",
            color = overlay.primaryContent,
            style = if (isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSettingsSheet(
    tracks: TrackList,
    currentSpeed: Float,
    speedPresets: List<Float>,
    hwdec: String,
    audioOutput: String,
    onPickSubtitle: () -> Unit,
    onSelectSubtitle: (Int) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectHwdec: (String) -> Unit,
    onSelectAudioOutput: (String) -> Unit,
    onDismiss: () -> Unit,
    scale: Float,
    borderSize: Float,
    bold: Boolean,
    onScaleChange: (Float) -> Unit,
    onBorderChange: (Float) -> Unit,
    onBoldChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subStyleOverride: String = "no",
    onSubStyleOverrideChange: (String) -> Unit = {},
    subDelaySec: Double = 0.0,
    onAdjustSubDelay: (Double) -> Unit = {},
    onResetSubDelay: () -> Unit = {},
    audioDelayMs: Long = 0L,
    onAdjustAudioDelayMs: (Long) -> Unit = {},
    onResetAudioDelayMs: () -> Unit = {},
    showHdrBrightnessSlider: Boolean = false,
    hdrOverlayBrightness: Float = 0.72f,
    onHdrOverlayBrightnessChange: (Float) -> Unit = {},
    hasExtensions: Boolean = false,
    videoAspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode =
        io.github.beingnoability.uvuplayer.core.player.VideoAspectMode.FIT,
    onSelectVideoAspectMode: (io.github.beingnoability.uvuplayer.core.player.VideoAspectMode) -> Unit = {},
    onSwitchSessionEngine: ((io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind) -> Unit)? = null,
    onPickSiblingSubtitle: (() -> Unit)? = null,
    activeEngineKind: io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind =
        io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MEDIA3,
    isTv: Boolean = false,
    initialPane: PlayerSettingsPane = PlayerSettingsPane.SUBTITLE,
) {
    val spacing = UvUDesignTokens.spacing
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    var pane by remember(initialPane) { mutableStateOf(initialPane) }
    val initialPaneFocusRequester = remember { FocusRequester() }
    val firstContentFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv, initialPane) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            if (runCatching { firstContentFocusRequester.requestFocus() }.isFailure) {
                runCatching { initialPaneFocusRequester.requestFocus() }
            }
        }
    }

    val paneEntries = remember {
        listOf(
            PlayerSettingsPane.SUBTITLE to "字幕",
            PlayerSettingsPane.AUDIO to "音轨",
            PlayerSettingsPane.SPEED to "倍速",
            PlayerSettingsPane.VIDEO to "视频",
        )
    }

    val settingsPaneList: @Composable (Modifier) -> Unit = { listModifier ->
        LazyColumn(
            modifier = listModifier.focusGroup(),
            contentPadding = PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            when (pane) {
                PlayerSettingsPane.SUBTITLE -> {
                    val subtitles = tracks.subtitle
                    if (subtitles.isNotEmpty()) {
                        item(key = "sub-off") {
                            UvURadioRow(
                                label = "关闭字幕",
                                selected = subtitles.none { it.selected },
                                onSelect = { onSelectSubtitle(0) },
                                modifier = Modifier.focusRequester(firstContentFocusRequester),
                                horizontalPadding = 0.dp,
                                verticalPadding = 6.dp,
                                boldWhenSelected = true,
                            )
                        }
                        items(subtitles, key = { "sub-${it.id}" }) { track ->
                            UvURadioRow(
                                label = trackLabel(track),
                                selected = track.selected,
                                onSelect = { onSelectSubtitle(track.id) },
                                horizontalPadding = 0.dp,
                                verticalPadding = 6.dp,
                                boldWhenSelected = true,
                            )
                        }
                    } else {
                        item(key = "sub-empty") {
                            Text(
                                "无可用字幕轨",
                                Modifier.padding(spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    item(key = "sub-pick-ext") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        OutlinedButton(
                            onClick = onPickSubtitle,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (subtitles.isEmpty()) Modifier.focusRequester(firstContentFocusRequester)
                                    else Modifier,
                                )
                                .tvFocusHighlight(),
                        ) {
                            Icon(Icons.Filled.Subtitles, null, Modifier.padding(end = spacing.xs).size(18.dp))
                            Text("加载外挂字幕(.srt/.ass/.sup)")
                        }
                    }
                    if (onPickSiblingSubtitle != null) {
                        item(key = "sub-pick-sibling") {
                            OutlinedButton(
                                onClick = onPickSiblingSubtitle,
                                modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                            ) {
                                Icon(Icons.Filled.Subtitles, null, Modifier.padding(end = spacing.xs).size(18.dp))
                                Text("从同目录选择字幕")
                            }
                        }
                    }
                    item(key = "sub-scale") {
                        UvUDeferredSliderRow(
                            title = "字号缩放",
                            valueLabel = { "%.1fx".format(it) },
                            value = scale.coerceIn(0.5f, 2.5f),
                            valueRange = 0.5f..2.5f,
                            onCommitValue = onScaleChange,
                            isTv = isTv,
                        )
                    }
                    item(key = "sub-border") {
                        UvUDeferredSliderRow(
                            title = "描边粗细",
                            valueLabel = { "%.1f".format(it) },
                            value = borderSize.coerceIn(0f, 5f),
                            valueRange = 0f..5f,
                            onCommitValue = onBorderChange,
                            isTv = isTv,
                        )
                    }
                    item(key = "sub-bold") {
                        UvUSwitchRow(
                            title = "字幕粗体",
                            checked = bold,
                            onCheckedChange = onBoldChange,
                            horizontalPadding = 0.dp,
                            verticalPadding = 6.dp,
                        )
                    }
                    if (showHdrBrightnessSlider) {
                        item(key = "sub-hdr-brightness") {
                            UvUDeferredSliderRow(
                                title = if (hasExtensions) "HDR 字幕与弹幕亮度" else "HDR 字幕亮度",
                                valueLabel = { "${"%.0f%%".format(it * 100)}" },
                                value = hdrOverlayBrightness.coerceIn(0.4f, 1.0f),
                                valueRange = 0.4f..1.0f,
                                onCommitValue = onHdrOverlayBrightnessChange,
                                isTv = isTv,
                            )
                        }
                    }
                    item(key = "sub-ass-override-header") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("ASS 特效样式策略", style = MaterialTheme.typography.labelLarge)
                    }
                    items(
                        PlaybackOptionDescriptors.subtitleStyleOverrideOptions,
                        key = { "sub-override-${it.value}" },
                    ) { option ->
                        UvURadioRow(
                            label = option.label,
                            selected = subStyleOverride == option.value,
                            onSelect = { onSubStyleOverrideChange(option.value) },
                            horizontalPadding = 0.dp,
                            verticalPadding = 6.dp,
                            boldWhenSelected = true,
                        )
                    }
                    item(key = "sub-delay") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("字幕时间偏移", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val delayLabel = if (abs(subDelaySec) < 0.05) {
                                "0.0s"
                            } else {
                                java.lang.String.format(java.util.Locale.US, "%+.1fs", subDelaySec)
                            }
                            listOf(
                                "-0.5s" to { onAdjustSubDelay(-0.5) },
                                "-0.1s" to { onAdjustSubDelay(-0.1) },
                                delayLabel to onResetSubDelay,
                                "+0.1s" to { onAdjustSubDelay(0.1) },
                                "+0.5s" to { onAdjustSubDelay(0.5) },
                            ).forEachIndexed { idx, (label, action) ->
                                val isCenter = idx == 2
                                Surface(
                                    color = if (isCenter && abs(subDelaySec) >= 0.05) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    shape = UvUShapes.small,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .tvFocusHighlight(shape = UvUShapes.small)
                                        .clip(UvUShapes.small)
                                        .clickable(onClick = action),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                PlayerSettingsPane.AUDIO -> {
                    val audioTracks = tracks.audio
                    if (audioTracks.isEmpty()) {
                        item(key = "aud-empty") {
                            Text(
                                "无可用音轨",
                                Modifier.padding(spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    itemsIndexed(audioTracks, key = { _, it -> "aud-${it.id}" }) { idx, track ->
                        UvURadioRow(
                            label = trackLabel(track),
                            selected = track.selected,
                            onSelect = { onSelectAudio(track.id) },
                            modifier = if (idx == 0) Modifier.focusRequester(firstContentFocusRequester) else Modifier,
                            horizontalPadding = 0.dp,
                            verticalPadding = 6.dp,
                            boldWhenSelected = true,
                        )
                    }
                    item(key = "aud-delay") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("音频时间偏移", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val delayLabel = if (audioDelayMs == 0L) {
                                "0ms"
                            } else {
                                java.lang.String.format(java.util.Locale.US, "%+dms", audioDelayMs)
                            }
                            listOf(
                                "-100ms" to { onAdjustAudioDelayMs(-100L) },
                                "-20ms" to { onAdjustAudioDelayMs(-20L) },
                                delayLabel to onResetAudioDelayMs,
                                "+20ms" to { onAdjustAudioDelayMs(20L) },
                                "+100ms" to { onAdjustAudioDelayMs(100L) },
                            ).forEachIndexed { idx, (label, action) ->
                                val isCenter = idx == 2
                                Surface(
                                    color = if (isCenter && audioDelayMs != 0L) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    shape = UvUShapes.small,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .then(
                                            if (audioTracks.isEmpty() && idx == 0) {
                                                Modifier.focusRequester(firstContentFocusRequester)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .tvFocusHighlight(shape = UvUShapes.small)
                                        .clip(UvUShapes.small)
                                        .clickable(onClick = action),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                        item(key = "ao-header") {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            Text("音频输出后端（兼容内核）", style = MaterialTheme.typography.labelLarge)
                        }
                        items(
                            PlaybackOptionDescriptors.audioOutputOptions,
                            key = { "ao-${it.value}" },
                        ) { option ->
                            UvURadioRow(
                                label = option.label,
                                selected = audioOutput == option.value,
                                onSelect = { onSelectAudioOutput(option.value) },
                                horizontalPadding = 0.dp,
                                verticalPadding = 6.dp,
                                boldWhenSelected = true,
                            )
                        }
                    }
                }
                // 2x4 紧凑倍速胶囊网格
                PlayerSettingsPane.SPEED -> item(key = "speed-grid") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            "播放倍速",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        speedPresets.chunked(4).forEachIndexed { rowIdx, rowPresets ->
                            Row(
                                modifier = Modifier.fillMaxWidth().focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                rowPresets.forEachIndexed { colIdx, speed ->
                                    val selected = abs(currentSpeed - speed) < 0.001f
                                    Surface(
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        },
                                        shape = UvUShapes.small,
                                        border = if (selected) {
                                            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                        } else {
                                            null
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .then(
                                                if (rowIdx == 0 && colIdx == 0) {
                                                    Modifier.focusRequester(firstContentFocusRequester)
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            .tvFocusHighlight(shape = UvUShapes.small)
                                            .clip(UvUShapes.small)
                                            .clickable { onSelectSpeed(speed) },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = formatSpeed(speed),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                            )
                                        }
                                    }
                                }
                                repeat(4 - rowPresets.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                PlayerSettingsPane.VIDEO -> {
                    item(key = "aspect-header") {
                        Text("画面比例 / 填充模式", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            io.github.beingnoability.uvuplayer.core.player.VideoAspectMode.entries.forEachIndexed { idx, mode ->
                                val selected = videoAspectMode == mode
                                Surface(
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    shape = UvUShapes.small,
                                    border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .then(
                                            if (idx == 0) Modifier.focusRequester(firstContentFocusRequester)
                                            else Modifier,
                                        )
                                        .tvFocusHighlight(shape = UvUShapes.small)
                                        .clip(UvUShapes.small)
                                        .clickable { onSelectVideoAspectMode(mode) },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = mode.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (onSwitchSessionEngine != null) {
                        item(key = "session-engine-switch") {
                            val targetEngine = if (activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MEDIA3) {
                                io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV
                            } else {
                                io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MEDIA3
                            }
                            val targetLabel = if (targetEngine == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                                "切换至兼容内核 (MPV) 重播"
                            } else {
                                "切换至 Media3 主核重播"
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            Text(
                                text = "当前播放内核：${activeEngineKind.displayName}",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = {
                                    onDismiss()
                                    onSwitchSessionEngine(targetEngine)
                                },
                                modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                            ) {
                                Icon(Icons.Rounded.SwapHoriz, null, Modifier.padding(end = spacing.xs).size(18.dp))
                                Text(targetLabel)
                            }
                            Text(
                                text = "仅对本次播放生效，不改变全局默认播放引擎",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    if (activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                        item(key = "hwdec-header") {
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            Text("硬件解码模式（兼容内核）", style = MaterialTheme.typography.labelLarge)
                        }
                        items(
                            PlaybackOptionDescriptors.hwdecOptions,
                            key = { "hw-${it.value}" },
                        ) { option ->
                            UvURadioRow(
                                label = option.label,
                                selected = hwdec == option.value,
                                onSelect = { onSelectHwdec(option.value) },
                                horizontalPadding = 0.dp,
                                verticalPadding = 6.dp,
                                boldWhenSelected = true,
                            )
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
            phoneWidthDp = 340.dp,
            tvWidthDp = 420.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("播放设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Close, contentDescription = "关闭")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    paneEntries.forEach { (tabPane, label) ->
                        val selected = pane == tabPane
                        Surface(
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            shape = UvUShapes.small,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .then(
                                    if (tabPane == initialPane) Modifier.focusRequester(initialPaneFocusRequester)
                                    else Modifier,
                                )
                                .tvFocusHighlight(shape = UvUShapes.small)
                                .clip(UvUShapes.small)
                                .clickable { pane = tabPane },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    settingsPaneList(Modifier.fillMaxSize())
                }
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val windowHeightDp = rememberWindowContainerHeightDp()
        val sheetHeight = (windowHeightDp * 0.78f).coerceIn(260.dp, 480.dp)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            dragHandle = { BottomSheetDefaults.DragHandle() },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                Modifier.fillMaxWidth().height(sheetHeight).padding(horizontal = spacing.lg, vertical = spacing.sm),
            ) {
                Text("播放设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(spacing.md))
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(spacing.md)) {
                    Column(
                        Modifier.width(104.dp).fillMaxHeight().focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(spacing.sm),
                    ) {
                        paneEntries.forEach { (tabPane, label) ->
                            SettingsPaneButton(
                                text = label,
                                selected = pane == tabPane,
                                modifier = if (tabPane == initialPane) {
                                    Modifier.focusRequester(initialPaneFocusRequester)
                                } else {
                                    Modifier
                                },
                            ) {
                                pane = tabPane
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        settingsPaneList(Modifier.fillMaxSize())
                    }
                }
                Spacer(Modifier.height(spacing.sm))
            }
        }
    }
}

@Composable
private fun SettingsPaneButton(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(horizontal = spacing.md, vertical = spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            if (selected) Icon(Icons.Filled.Check, null, Modifier.size(18.dp))
        }
    }
}

/** 统一归一化 Media3 MIME 尾段、外挂后缀与 MPV/FFmpeg 原始轨道编码名，输出紧凑可读格式徽标。 */
internal fun formatTrackCodecBadge(codec: String?): String? {
    val raw = codec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = raw.substringAfterLast('/')
    return when (normalized) {
        "x-ssa", "x-ass", "ass", "ssa" -> "ASS"
        "x-subrip", "subrip", "srt" -> "SRT"
        "vtt", "webvtt" -> "VTT"
        "pgs", "hdmv_pgs_subtitle", "sup", "x-pgs" -> "PGS"
        "dvbsub", "dvb_subtitle", "dvbsubs" -> "DVB"
        "vobsub", "dvd_subtitle", "dvdsub", "idx" -> "VobSub"
        "tx3g", "mov_text", "ttml", "ttml+xml" -> "TXT"
        "eac3", "e-ac-3", "eac3-joc", "ec-3" -> "EAC3"
        "ac3", "ac-3" -> "AC3"
        "truehd", "true-hd", "mlp" -> "TrueHD"
        "dts", "vnd.dts", "vnd.dts.hd", "dca" -> "DTS"
        "aac", "mp4a-latm", "mp4a" -> "AAC"
        "flac" -> "FLAC"
        "opus" -> "Opus"
        "vorbis" -> "Vorbis"
        "alac" -> "ALAC"
        "mpeg", "mp3" -> "MP3"
        "raw" -> "PCM"
        else -> when {
            normalized.startsWith("pcm_") -> "PCM"
            normalized.startsWith("dts") -> "DTS"
            normalized.length in 2..8 && normalized.all { it.isLetterOrDigit() || it == '-' } ->
                normalized.uppercase()
            else -> null
        }
    }
}

internal fun trackLabel(track: TrackInfo): String = buildString {
    val decodedTitle = track.title?.let { raw ->
        if (track.external && '%' in raw) decodeUrlComponentPreservingPlus(raw) else raw
    }
    decodedTitle?.let { append(it) }
    track.lang?.takeIf { it.isNotBlank() }?.let { lang ->
        if (isNotEmpty()) append(" · ")
        append(lang)
    }
    val badge = formatTrackCodecBadge(track.codec)
    if (badge != null && (decodedTitle == null || !titleContainsCodecBadge(decodedTitle, badge))) {
        if (isNotEmpty()) append(" · ")
        append(badge)
    }
    if (track.external) {
        if (isNotEmpty()) append(" · ")
        append("外挂")
    }
    if (isEmpty()) append("轨道 ${track.id}")
}

private fun titleContainsCodecBadge(title: String, badge: String): Boolean {
    val pattern = Regex("(?<![A-Za-z0-9])${Regex.escape(badge)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(title)
}

private fun formatSpeed(speed: Float): String =
    if (speed == 1f) "1x" else "${"%.2f".format(speed).trimEnd('0').trimEnd('.')}x"

@Composable
internal fun GestureHint(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    Row(
        modifier = modifier
            .padding(top = spacing.xl)
            .background(overlay.chipSurface, shape = RoundedCornerShape(12.dp))
            .padding(horizontal = spacing.lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = overlay.primaryContent, modifier = Modifier.padding(end = spacing.sm))
        }
        Text(text, color = overlay.primaryContent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

/** 5 秒可取消的播完自动连播倒计时胶囊（TV 自动聚焦「立即下一集」，按返回仅取消倒计时）。 */
@Composable
internal fun AutoNextCountdownPill(
    secondsLeft: Int,
    nextTitle: String,
    isTv: Boolean,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val playNowFocusRequester = remember { FocusRequester() }
    val cleanNextTitle = remember(nextTitle) { cleanPlayerOverlayTitle(nextTitle) }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { playNowFocusRequester.requestFocus() }
        }
    }

    Surface(
        color = overlay.panelSurface,
        contentColor = overlay.primaryContent,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.widthIn(min = 260.dp, max = if (isTv) 420.dp else 360.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "${secondsLeft} 秒后自动播放下一集",
                style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = overlay.primaryContent,
            )
            if (cleanNextTitle.isNotBlank()) {
                Text(
                    text = cleanNextTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = overlay.secondaryContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text("取消")
                }
                FilledTonalButton(
                    onClick = onPlayNow,
                    modifier = Modifier
                        .focusRequester(playNowFocusRequester)
                        .tvFocusHighlight(),
                ) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("立即下一集")
                }
            }
        }
    }
}

@Composable
internal fun PlaybackErrorOverlay(
    error: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    alternateEngineLabel: String? = null,
    onSwitchEngine: (() -> Unit)? = null,
) {
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    val (title, hint) = friendlyError(error)
    val retryFocusRequester = remember { FocusRequester() }
    LaunchedEffect(error) {
        runCatching { retryFocusRequester.requestFocus() }
    }
    Box(modifier = modifier.background(overlay.scrim.copy(alpha = 0.85f)), contentAlignment = Alignment.Center) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(max = 400.dp).padding(spacing.xl),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Filled.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(56.dp),
                )
                Spacer(Modifier.height(spacing.lg))
                Text(
                    title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (hint != null) {
                    Spacer(Modifier.height(spacing.sm))
                    Text(
                        hint,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(spacing.lg))
                Text(
                    error,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(spacing.xl))
                Row(horizontalArrangement = Arrangement.spacedBy(spacing.md), modifier = Modifier.focusGroup()) {
                    OutlinedButton(onClick = onBack, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("返回")
                    }
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .focusRequester(retryFocusRequester)
                            .tvFocusHighlight(),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重试")
                    }
                }
                if (alternateEngineLabel != null && onSwitchEngine != null) {
                    Spacer(Modifier.height(spacing.sm))
                    FilledTonalButton(
                        onClick = onSwitchEngine,
                        modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                    ) {
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("尝试使用$alternateEngineLabel")
                    }
                }
            }
        }
    }
}

internal fun friendlyError(error: String): Pair<String, String?> {
    MediaSourceRegistry.allProviders().firstNotNullOfOrNull { it.formatPlaybackError(error) }?.let { return it }
    val e = error.lowercase()
    return when {
        "unreachable" in e || "network" in e || "timed out" in e || "timeout" in e ->
            "网络连接失败" to "请检查网络或服务器是否可达"
        "permission" in e || "401" in e || "403" in e || "unauthorized" in e || "forbidden" in e ->
            "无访问权限" to "账号密码错误，或服务器拒绝访问该文件"
        "404" in e || "not found" in e ->
            "文件不存在" to "URL 已失效或路径错误"
        "tls" in e || "certificate" in e || "ssl" in e || "handshake" in e ->
            "HTTPS 证书验证失败" to "可在「媒体源 → 编辑 WebDAV 连接」开启该连接的自签 HTTPS 证书后重试"
        "no such file" in e || "enoent" in e ->
            "找不到媒体文件，可能已被移动或删除" to "请确认文件路径或返回重新选择"
        "loading failed" in e || "failed to open" in e ->
            "无法加载视频" to "格式不支持、链接失效或服务器拒绝"
        "mpv create failed" in e ->
            "播放内核启动失败" to "尝试重启 App；若反复出现请开启日志反馈"
        else -> "播放失败" to null
    }
}
