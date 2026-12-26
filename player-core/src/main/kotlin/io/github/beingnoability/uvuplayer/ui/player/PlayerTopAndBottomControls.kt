package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.ui.components.cleanPlayerOverlayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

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
    val partition = remember(actions, maxSlots) { partitionControlBarActions(actions, maxSlots) }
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
        IconButton(onClick = { onTriggerAction(item) }, enabled = action.enabled, modifier = buttonModifier) {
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
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.player_cd_more_ext_actions), tint = overlay.primaryContent)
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
                                tint = if (action.highlighted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        trailingIcon = if (action.active) ({ Icon(Icons.Filled.Check, contentDescription = null) }) else null,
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

/** 手机播放器顶栏：平滑纵向影院渐变、清洗视频扩展名标题、低频项收纳进「更多」抽屉。 */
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
            .background(Brush.verticalGradient(listOf(overlay.scrim.copy(alpha = 0.84f), Color.Transparent)))
            .padding(horizontal = spacing.tvOverscanHorizontal, vertical = spacing.tvOverscanVertical)
    } else {
        val insetsModifier = if (compactPortrait) {
            Modifier
        } else {
            Modifier.windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        }
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xBA000000), Color(0x4A000000), Color.Transparent)))
            .then(insetsModifier)
            .padding(horizontal = if (compactPortrait) spacing.xs else spacing.sm, vertical = 4.dp)
    }

    val playingFallback = stringResource(R.string.player_playing_fallback_title)
    val cleanTitle = remember(uiModel.playTitle, uiModel.mediaInfo?.title, playingFallback) {
        cleanPlayerOverlayTitle(uiModel.playTitle.ifBlank { uiModel.mediaInfo?.title ?: playingFallback })
    }

    BoxWithConstraints(modifier = containerModifier) {
        val maxExtensionSlots = if (isTv) {
            val builtInCount = if (showEpisodeQueueInTopBar && callbacks.onOpenEpisodeQueue != null) 4 else 3
            val reservedWidthDp = 48f * builtInCount + 8f * (builtInCount + 2) + 120f
            computeControlBarMaxExtensionSlots(maxWidth.value, reservedWidthDp, maxCap = 4, slotWidthDp = 56f)
        } else {
            val reservedWidthDp = 48f * 3 + (if (compactPortrait) 8f else 16f) + 88f
            computeControlBarMaxExtensionSlots(maxWidth.value, reservedWidthDp, maxCap = if (compactPortrait) 2 else 3)
        }
        PlayerTopBarRow(uiModel, callbacks, cleanTitle, maxExtensionSlots, showEpisodeQueueInTopBar, focusModifiers)
    }
}

@Composable
private fun PlayerTopBarRow(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    cleanTitle: String,
    maxExtensionSlots: Int,
    showEpisodeQueueInTopBar: Boolean,
    focusModifiers: PlayerTopBarFocusModifiers,
) {
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val overlay = UvUDesignTokens.overlay
    val isTv = uiModel.isTv
    val buttonSizeModifier = if (isTv) Modifier.size(48.dp) else Modifier
    val sleepBadge = formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)
    val abLoopBadge = formatAbLoopBadgeLabel(context, uiModel.abLoopState)

    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (isTv) Arrangement.spacedBy(spacing.sm) else Arrangement.Start,
    ) {
        IconButton(onClick = callbacks.onBack, modifier = buttonSizeModifier.then(focusModifiers.back).tvFocusHighlight()) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.player_cd_back), tint = overlay.primaryContent)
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
                IconButton(onClick = openQueue, modifier = buttonSizeModifier.then(focusModifiers.episodeQueue).tvFocusHighlight()) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = stringResource(R.string.player_cd_episodes), tint = overlay.primaryContent)
                }
            }
        }
        if (abLoopBadge != null) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.88f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.padding(end = 4.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = callbacks.onOpenMoreActions),
            ) {
                Text(
                    text = abLoopBadge,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }
        if (sleepBadge != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.padding(end = 4.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = callbacks.onOpenMoreActions),
            ) {
                Text(
                    text = stringResource(R.string.player_sleep_timer_chip, sleepBadge),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }
        IconButton(onClick = callbacks.onOpenSettings, modifier = buttonSizeModifier.then(focusModifiers.settings).tvFocusHighlight()) {
            Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.player_cd_settings), tint = overlay.primaryContent)
        }
        IconButton(onClick = callbacks.onOpenMoreActions, modifier = buttonSizeModifier.then(focusModifiers.info).tvFocusHighlight()) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.player_cd_more),
                tint = if (uiModel.showInfoPanel || sleepBadge != null || abLoopBadge != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    overlay.primaryContent
                },
            )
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
            if (interactive) {
                Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.any { it.pressed && !it.previousPressed }) currentOnInteraction()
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
            Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        }

        PlayerTopBar(uiModel = uiModel, callbacks = callbacks, showEpisodeQueueInTopBar = false, modifier = Modifier.align(Alignment.TopCenter))

        if (!uiModel.isTv && !compactPortrait) {
            Surface(
                color = UvUDesignTokens.overlay.chipSurface,
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
                    .padding(start = 14.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = callbacks.onToggleScreenLock),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.LockOpen, contentDescription = stringResource(R.string.player_cd_lock_screen), tint = UvUDesignTokens.overlay.primaryContent, modifier = Modifier.size(20.dp))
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
                    text = stringResource(R.string.player_btn_reset_zoom, "%.1fx".format(uiModel.activeVideoZoom)),
                    color = UvUDesignTokens.overlay.primaryContent,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        val isLandscapeNow = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        PlaybackBottomBar(
            positionFlow = positionFlow,
            state = PlaybackBottomBarState(
                durationMs = uiModel.state.durationMs,
                paused = uiModel.state.paused,
                buffering = uiModel.state.buffering,
                isFullscreen = isLandscapeNow,
                compactPortrait = compactPortrait,
                currentSpeed = uiModel.state.rate,
                chapters = uiModel.chapters,
                hasEpisodeQueue = uiModel.hasEpisodeQueue,
                hasPreviousEpisode = uiModel.hasPreviousEpisode,
                hasNextEpisode = uiModel.hasNextEpisode,
                queueIndex = uiModel.queueIndex,
                queueSize = uiModel.queueSize,
                timelineDensityCurve = uiModel.timelineDensityCurve,
            ),
            callbacks = PlaybackBottomBarCallbacks(
                onPlayPause = callbacks.onPlayPause,
                onToggleFullscreen = callbacks.onToggleFullscreen,
                onOpenEpisodeQueue = callbacks.onOpenEpisodeQueue,
                onSeek = callbacks.onSeek,
                onSeekStarted = { callbacks.onSliderDraggingChange(true) },
                onSeekFinished = {
                    callbacks.onSliderDraggingChange(false)
                    callbacks.onRenewControlsDeadline(false)
                },
                onPreviousEpisode = callbacks.onPreviousEpisode,
                onNextEpisode = callbacks.onNextEpisode,
                onOpenSpeed = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SPEED) },
                onOpenSubtitles = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SUBTITLE) },
            ),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x52000000), Color(0xC8000000))))
                .then(bottomBarInsetsModifier)
                .padding(horizontal = if (compactPortrait) spacing.xs else spacing.sm, vertical = 2.dp)
                .focusGroup(),
        )
    }
}

@Immutable
internal data class PlaybackBottomBarState(
    val durationMs: Long,
    val paused: Boolean,
    val buffering: Boolean,
    val isFullscreen: Boolean,
    val compactPortrait: Boolean,
    val currentSpeed: Float = 1f,
    val chapters: List<ChapterInfo> = emptyList(),
    val hasEpisodeQueue: Boolean = false,
    val hasPreviousEpisode: Boolean = false,
    val hasNextEpisode: Boolean = false,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
)

@Immutable
internal data class PlaybackBottomBarCallbacks(
    val onPlayPause: () -> Unit,
    val onToggleFullscreen: (() -> Unit)?,
    val onOpenEpisodeQueue: (() -> Unit)?,
    val onSeek: (Long) -> Unit,
    val onSeekStarted: () -> Unit,
    val onSeekFinished: () -> Unit,
    val onPreviousEpisode: (() -> Unit)? = null,
    val onNextEpisode: (() -> Unit)? = null,
    val onOpenSpeed: (() -> Unit)? = null,
    val onOpenSubtitles: (() -> Unit)? = null,
)

@Composable
internal fun PlaybackBottomBar(
    positionFlow: StateFlow<Long>,
    state: PlaybackBottomBarState,
    callbacks: PlaybackBottomBarCallbacks,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val duration = state.durationMs.coerceAtLeast(1)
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

    LaunchedEffect(positionMs, pendingSeekMs) {
        if (pendingSeekMs >= 0 && abs(positionMs - seekFromMs) > 500 && abs(positionMs - pendingSeekMs) < 2000) {
            pendingSeekMs = -1L
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (sliderDragging) {
            Surface(color = overlay.chipSurface, shape = RoundedCornerShape(10.dp), modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 2.dp)) {
                Text(
                    text = formatSeekPreviewLabel(targetMs = displayPos, chapters = state.chapters),
                    color = overlay.primaryContent,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        val hasDensity = !state.timelineDensityCurve.isEmpty
        PlaybackBottomProgressRow(
            displayPos = displayPos,
            durationMs = state.durationMs,
            displayedValue = displayedValue,
            chapters = state.chapters,
            timelineDensityCurve = state.timelineDensityCurve,
            sliderHeight = (if (state.compactPortrait) 28.dp else 32.dp) + if (hasDensity) 14.dp else 0.dp,
            onSliderValueChange = { ratio ->
                if (!sliderDragging) {
                    sliderDragging = true
                    callbacks.onSeekStarted()
                }
                sliderValue = ratio
            },
            onSliderValueChangeFinished = {
                val target = (sliderValue * duration).toLong()
                seekFromMs = positionMs
                callbacks.onSeek(target)
                pendingSeekMs = target
                sliderDragging = false
                callbacks.onSeekFinished()
            },
        )
        PlaybackBottomActionRow(state = state, callbacks = callbacks)
    }
}

@Composable
private fun PlaybackBottomProgressRow(
    displayPos: Long,
    durationMs: Long,
    displayedValue: Float,
    chapters: List<ChapterInfo>,
    timelineDensityCurve: TimelineDensityCurve,
    sliderHeight: Dp,
    onSliderValueChange: (Float) -> Unit,
    onSliderValueChangeFinished: () -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    val timeTopPadding = if (timelineDensityCurve.isEmpty) 0.dp else 14.dp
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(formatTimeMs(displayPos), color = overlay.primaryContent, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 4.dp, top = timeTopPadding))
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            CompactPlaybackSlider(
                value = displayedValue,
                chapters = chapters,
                durationMs = durationMs,
                timelineDensityCurve = timelineDensityCurve,
                onValueChange = onSliderValueChange,
                onValueChangeFinished = onSliderValueChangeFinished,
                modifier = Modifier.weight(1f).height(sliderHeight),
            )
        }
        Text(formatTimeMs(durationMs), color = overlay.secondaryContent, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, modifier = Modifier.padding(end = 4.dp, top = timeTopPadding))
    }
}

@Composable
private fun PlaybackBottomActionRow(
    state: PlaybackBottomBarState,
    callbacks: PlaybackBottomBarCallbacks,
) {
    val actionBtnSize = if (state.compactPortrait) 38.dp else 42.dp
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(modifier = Modifier.fillMaxWidth().height(if (state.compactPortrait) 40.dp else 44.dp), verticalAlignment = Alignment.CenterVertically) {
            PlaybackBottomTransportGroup(state = state, callbacks = callbacks, actionBtnSize = actionBtnSize)
            Spacer(Modifier.weight(1f))
            PlaybackBottomRightPillsGroup(state = state, callbacks = callbacks, actionBtnSize = actionBtnSize)
        }
    }
}

@Composable
private fun PlaybackBottomTransportGroup(
    state: PlaybackBottomBarState,
    callbacks: PlaybackBottomBarCallbacks,
    actionBtnSize: Dp,
) {
    val overlay = UvUDesignTokens.overlay
    val showEpisodeNav = state.hasEpisodeQueue && callbacks.onPreviousEpisode != null && callbacks.onNextEpisode != null
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        if (showEpisodeNav) {
            IconButton(onClick = callbacks.onPreviousEpisode, modifier = Modifier.size(actionBtnSize).tvFocusHighlight()) {
                Icon(
                    Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.player_cd_prev_episode),
                    tint = if (state.hasPreviousEpisode) overlay.primaryContent else overlay.secondaryContent.copy(alpha = 0.42f),
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        IconButton(onClick = callbacks.onPlayPause, enabled = true, modifier = Modifier.size(actionBtnSize).tvFocusHighlight()) {
            if (state.buffering && !state.paused) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = overlay.primaryContent, strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = if (state.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = stringResource(if (state.paused) R.string.player_cd_play else R.string.player_cd_pause),
                    tint = overlay.primaryContent,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        if (showEpisodeNav) {
            IconButton(onClick = callbacks.onNextEpisode, modifier = Modifier.size(actionBtnSize).tvFocusHighlight()) {
                Icon(
                    Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.player_cd_next_episode),
                    tint = if (state.hasNextEpisode) overlay.primaryContent else overlay.secondaryContent.copy(alpha = 0.42f),
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun PlaybackBottomRightPillsGroup(
    state: PlaybackBottomBarState,
    callbacks: PlaybackBottomBarCallbacks,
    actionBtnSize: Dp,
) {
    val overlay = UvUDesignTokens.overlay
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (state.compactPortrait) 4.dp else 6.dp)) {
        callbacks.onOpenSpeed?.let { openSpeed ->
            val speedActive = abs(state.currentSpeed - 1f) > 0.01f
            BottomBarPillChip(
                text = if (speedActive) formatSpeed(state.currentSpeed) else stringResource(R.string.player_btn_speed),
                highlighted = speedActive,
                onClick = openSpeed,
            )
        }
        callbacks.onOpenEpisodeQueue?.let { openQueue ->
            val queueText = if (state.queueIndex >= 0 && state.queueSize > 1) {
                stringResource(R.string.player_btn_episodes_count, state.queueIndex + 1, state.queueSize)
            } else {
                stringResource(R.string.player_btn_episodes)
            }
            BottomBarPillChip(text = queueText, highlighted = false, onClick = openQueue)
        }
        if (!state.compactPortrait && callbacks.onOpenSubtitles != null) {
            BottomBarPillChip(text = stringResource(R.string.player_btn_subtitles), highlighted = false, onClick = callbacks.onOpenSubtitles)
        }
        callbacks.onToggleFullscreen?.let { toggle ->
            IconButton(onClick = toggle, modifier = Modifier.size(actionBtnSize).tvFocusHighlight()) {
                Icon(
                    imageVector = if (state.isFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                    contentDescription = stringResource(if (state.isFullscreen) R.string.player_cd_exit_fullscreen else R.string.player_cd_enter_fullscreen),
                    tint = overlay.primaryContent,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun BottomBarPillChip(text: String, highlighted: Boolean, onClick: () -> Unit) {
    val overlay = UvUDesignTokens.overlay
    Surface(
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f) else overlay.chipSurface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.height(30.dp).tvFocusHighlight(shape = RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick),
    ) {
        Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
            Text(
                text = text,
                color = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else overlay.primaryContent,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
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
    chapters: List<ChapterInfo> = emptyList(),
    durationMs: Long = 0L,
    timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
) {
    val overlay = UvUDesignTokens.overlay
    val sliderColors = SliderDefaults.colors(
        activeTrackColor = overlay.primaryContent,
        inactiveTrackColor = overlay.primaryContent.copy(alpha = 0.35f),
    )
    Column(modifier = modifier) {
        if (!timelineDensityCurve.isEmpty) {
            TimelineDensityCurveCanvas(
                curve = timelineDensityCurve,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
                    .height(14.dp),
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            modifier = Modifier.fillMaxWidth().weight(1f),
            colors = sliderColors,
            thumb = {
                Box(modifier = Modifier.size(12.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(12.dp).background(overlay.primaryContent, CircleShape))
                }
            },
            track = { sliderState ->
                Box(modifier = Modifier.fillMaxWidth().height(12.dp), contentAlignment = Alignment.Center) {
                    SliderDefaults.Track(
                        sliderState = sliderState,
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        enabled = true,
                        colors = sliderColors,
                        drawStopIndicator = null,
                        thumbTrackGapSize = 0.dp,
                        trackInsideCornerSize = 1.dp,
                    )
                    if (chapters.isNotEmpty() && durationMs > 0L) {
                        val tickColor = overlay.primaryContent.copy(alpha = 0.85f)
                        Canvas(modifier = Modifier.fillMaxWidth().height(6.dp)) {
                            for (chapter in chapters) {
                                if (chapter.timeMs <= 0L || chapter.timeMs >= durationMs) continue
                                val frac = (chapter.timeMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                                drawCircle(color = tickColor, radius = 2.2f.dp.toPx(), center = Offset(size.width * frac, size.height / 2f))
                            }
                        }
                    }
                }
            },
        )
    }
}

/**
 * 协议中立的单次 Canvas Path 进度条密度曲线：
 * - 空曲线零绘制（pure/play 零开销）；
 * - 复用 `remember { Path() }` + `rewind()` 实现每帧零堆分配，且完全非聚焦不干扰 TV 遥控。
 */
@Composable
internal fun TimelineDensityCurveCanvas(
    curve: TimelineDensityCurve,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    if (curve.isEmpty) return
    val buckets = curve.buckets
    val fillPath = remember { Path() }
    val strokePath = remember { Path() }
    val fillColor = color.copy(alpha = 0.28f)
    val strokeColor = color.copy(alpha = 0.62f)
    Canvas(modifier = modifier) {
        val count = buckets.size
        if (count < 2 || size.width <= 0f || size.height <= 0f) return@Canvas
        val w = size.width
        val h = size.height
        val stepX = w / (count - 1).toFloat()
        fillPath.rewind()
        strokePath.rewind()
        fillPath.moveTo(0f, h)
        var prevX = 0f
        var prevY = h * (1f - buckets[0].coerceIn(0f, 1f))
        fillPath.lineTo(prevX, prevY)
        strokePath.moveTo(prevX, prevY)
        for (i in 1 until count) {
            val x = i * stepX
            val y = h * (1f - buckets[i].coerceIn(0f, 1f))
            val midX = (prevX + x) * 0.5f
            val midY = (prevY + y) * 0.5f
            fillPath.quadraticTo(prevX, prevY, midX, midY)
            strokePath.quadraticTo(prevX, prevY, midX, midY)
            prevX = x
            prevY = y
        }
        fillPath.lineTo(w, prevY)
        fillPath.lineTo(w, h)
        fillPath.close()
        strokePath.lineTo(w, prevY)
        drawPath(path = fillPath, color = fillColor)
        drawPath(path = strokePath, color = strokeColor, style = Stroke(width = 1.25.dp.toPx()))
    }
}
