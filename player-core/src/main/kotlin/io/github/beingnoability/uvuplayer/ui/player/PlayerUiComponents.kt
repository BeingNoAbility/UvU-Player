package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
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
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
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

/** 横屏进入来源：区分纯净版自动横屏与用户手动点全屏，供返回键决定直接退出还是退回竖屏。 */
internal enum class LandscapeEntrySource { NONE, AUTO_WIDE, USER_FULLSCREEN }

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
    isInPipMode: Boolean = false,
    isVerticalVideo: Boolean = false,
): PlayerPresentation = if (!isTv && !isInPipMode && !isVerticalVideo && hasPortraitCompanion && !fullscreenRequested && isPortraitOrientation) {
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
    // 竖屏全屏（如 9:16 竖屏视频铺满全屏）同样需要顶/底系统栏手势死区防与下拉通知栏/返回手势打架；
    // 竖屏伴随态（PORTRAIT_COMPANION）已由 presentation != FULLSCREEN 放行。
    if (
        presentation != PlayerPresentation.FULLSCREEN ||
        intent != PlayerGestureIntent.VERTICAL_DRAG ||
        height <= 0f
    ) return false
    return downY < topDeadZone || downY > height - bottomDeadZone
}

internal fun resolvePlaybackRecordTitle(
    playTitle: String,
    playUrl: String,
): String = playTitle.ifBlank { playUrl.substringBefore('?').substringAfterLast('/') }

/**
 * 横屏视频自动切横屏判定：仅对无竖屏伴随区（纯净版或评论功能已关闭）的横屏视频生效，
 * 彻底解耦评论区折叠态，确保竖屏收起评论停留在居中竖屏视图而非强切横屏。
 */
internal fun shouldAutoEnterLandscapeForWideVideo(
    isTv: Boolean,
    isInPipMode: Boolean,
    autoLandscapeForWideVideo: Boolean,
    anyPortraitCompanion: Boolean,
    userManuallyToggledOrientation: Boolean,
    isPortraitOrientation: Boolean,
    videoWidth: Int,
    videoHeight: Int,
    alreadyAppliedForEpisode: Boolean,
): Boolean = !isTv &&
    !isInPipMode &&
    autoLandscapeForWideVideo &&
    !anyPortraitCompanion &&
    !userManuallyToggledOrientation &&
    isPortraitOrientation &&
    videoWidth > videoHeight &&
    videoHeight > 0 &&
    !alreadyAppliedForEpisode

/**
 * 手机横屏态按返回键是否应先退回竖屏而非直接退出播放页：
 * - 开启竖屏伴随区（无论当前评论区展开还是收起）时，横屏按返回一律先回到竖屏；
 * - 无竖屏伴随区时，仅当用户手动点击全屏进入横屏才先回竖屏，自动横屏进入则单次返回直接退出。
 */
internal fun shouldBackReturnToPortrait(
    isTv: Boolean,
    isInPipMode: Boolean,
    isPortraitOrientation: Boolean,
    anyPortraitCompanion: Boolean,
    portraitFullscreenRequested: Boolean,
    landscapeEntrySource: LandscapeEntrySource,
): Boolean {
    if (isTv || isInPipMode || isPortraitOrientation) return false
    return anyPortraitCompanion ||
        (portraitFullscreenRequested && landscapeEntrySource == LandscapeEntrySource.USER_FULLSCREEN)
}

internal fun shouldEnablePlayerPredictiveBack(
    isTv: Boolean,
    hasAnyModal: Boolean,
    isScreenLocked: Boolean = false,
    willReturnToPortrait: Boolean = false,
): Boolean = !isTv && !hasAnyModal && !isScreenLocked && !willReturnToPortrait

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

/** 按优先级降序（同优先级保持声明顺序）稳定排序扩展控制动作。 */
internal fun sortControlBarActions(
    actions: List<ControlBarActionSlotItem>,
): List<ControlBarActionSlotItem> = actions.sortedByDescending { it.action.priority }

internal fun partitionControlBarActions(
    actions: List<ControlBarActionSlotItem>,
    maxSlots: Int,
): ControlBarActionPartition {
    val ordered = sortControlBarActions(actions)
    val forcedOverflow = ordered.filter { it.action.placement == ExtensionActionPlacement.OVERFLOW }
    val primaryCandidates = ordered.filter { it.action.placement == ExtensionActionPlacement.PRIMARY }
    if (maxSlots <= 0) return ControlBarActionPartition(emptyList(), primaryCandidates + forcedOverflow)
    val needsOverflowTrigger = forcedOverflow.isNotEmpty() || primaryCandidates.size > maxSlots
    if (!needsOverflowTrigger) {
        return ControlBarActionPartition(primaryCandidates, emptyList())
    }
    val directCount = (maxSlots - 1).coerceAtLeast(0)
    return ControlBarActionPartition(
        visibleActions = primaryCandidates.take(directCount),
        overflowActions = primaryCandidates.drop(directCount) + forcedOverflow,
    )
}

/** TV 底部胶囊条按 priority 与 placement 分区：PRIMARY 优先直出至上限，其余与 OVERFLOW 一并收纳进「更多」。 */
internal fun partitionTvExtensionActions(
    actions: List<ControlBarActionSlotItem>,
    maxDirectCapsules: Int,
): ControlBarActionPartition {
    val ordered = sortControlBarActions(actions)
    val forcedOverflow = ordered.filter { it.action.placement == ExtensionActionPlacement.OVERFLOW }
    val primaryCandidates = ordered.filter { it.action.placement == ExtensionActionPlacement.PRIMARY }
    val limit = maxDirectCapsules.coerceAtLeast(0)
    return ControlBarActionPartition(
        visibleActions = primaryCandidates.take(limit),
        overflowActions = primaryCandidates.drop(limit) + forcedOverflow,
    )
}

internal fun extensionActionIconVector(icon: ExtensionActionIcon): ImageVector = when (icon) {
    ExtensionActionIcon.Subtitles -> Icons.Filled.Subtitles
    ExtensionActionIcon.Danmaku -> Icons.Rounded.ChatBubbleOutline
    ExtensionActionIcon.Tune -> Icons.Filled.Tune
    ExtensionActionIcon.Comment -> Icons.AutoMirrored.Filled.Comment
    ExtensionActionIcon.Extension -> Icons.Filled.Extension
    is ExtensionActionIcon.CustomVector -> icon.imageVector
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
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.player_cd_more_ext_actions),
                    tint = overlay.primaryContent,
                )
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
    val context = LocalContext.current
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
    val playingFallback = stringResource(R.string.player_playing_fallback_title)
    val cleanTitle = remember(uiModel.playTitle, uiModel.mediaInfo?.title, playingFallback) {
        cleanPlayerOverlayTitle(uiModel.playTitle.ifBlank { uiModel.mediaInfo?.title ?: playingFallback })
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
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.player_cd_back),
                    tint = overlay.primaryContent,
                )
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
                            contentDescription = stringResource(R.string.player_cd_episodes),
                            tint = overlay.primaryContent,
                        )
                    }
                }
            }
            val sleepBadge = formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)
            if (sleepBadge != null) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = callbacks.onOpenMoreActions),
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
            IconButton(
                onClick = callbacks.onOpenSettings,
                modifier = buttonSizeModifier.then(focusModifiers.settings).tvFocusHighlight(),
            ) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.player_cd_settings),
                    tint = overlay.primaryContent,
                )
            }
            IconButton(
                onClick = callbacks.onOpenMoreActions,
                modifier = buttonSizeModifier.then(focusModifiers.info).tvFocusHighlight(),
            ) {
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.player_cd_more),
                    tint = if (uiModel.showInfoPanel || sleepBadge != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        overlay.primaryContent
                    },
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
                        contentDescription = stringResource(R.string.player_cd_lock_screen),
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
            durationMs = uiModel.state.durationMs,
            paused = uiModel.state.paused,
            buffering = uiModel.state.buffering,
            currentSpeed = uiModel.state.rate,
            chapters = uiModel.chapters,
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
            isFullscreen = isLandscapeNow,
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
    chapters: List<ChapterInfo> = emptyList(),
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
        if (sliderDragging) {
            Surface(
                color = overlay.chipSurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 2.dp),
            ) {
                Text(
                    text = formatSeekPreviewLabel(targetMs = displayPos, chapters = chapters),
                    color = overlay.primaryContent,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        // 上层：全宽紧凑进度条（含章节刻度点；竖屏压缩触控外扩盒至 28dp）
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
                    chapters = chapters,
                    durationMs = durationMs,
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
                                contentDescription = stringResource(R.string.player_cd_prev_episode),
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
                                contentDescription = stringResource(
                                    if (paused) R.string.player_cd_play else R.string.player_cd_pause,
                                ),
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
                                contentDescription = stringResource(R.string.player_cd_next_episode),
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
                                    text = if (abs(currentSpeed - 1f) > 0.01f) {
                                        formatSpeed(currentSpeed)
                                    } else {
                                        stringResource(R.string.player_btn_speed)
                                    },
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
                            stringResource(R.string.player_btn_episodes_count, queueIndex + 1, queueSize)
                        } else {
                            stringResource(R.string.player_btn_episodes)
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
                                    text = stringResource(R.string.player_btn_subtitles),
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
                                contentDescription = stringResource(
                                    if (isFullscreen) R.string.player_cd_exit_fullscreen else R.string.player_cd_enter_fullscreen,
                                ),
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
    chapters: List<ChapterInfo> = emptyList(),
    durationMs: Long = 0L,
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
                if (chapters.isNotEmpty() && durationMs > 0L) {
                    val tickColor = overlay.primaryContent.copy(alpha = 0.85f)
                    Canvas(modifier = Modifier.fillMaxWidth().height(6.dp)) {
                        for (chapter in chapters) {
                            if (chapter.timeMs <= 0L || chapter.timeMs >= durationMs) continue
                            val frac = (chapter.timeMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                            drawCircle(
                                color = tickColor,
                                radius = 2.2f.dp.toPx(),
                                center = Offset(size.width * frac, size.height / 2f),
                            )
                        }
                    }
                }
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
                    stringResource(R.string.player_queue_title),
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
                                stringResource(behavior.labelRes),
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
                stringResource(R.string.player_queue_progress, queue.currentIndex + 1, queue.items.size),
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
                        if (selected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = stringResource(R.string.player_cd_now_playing),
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
    val context = LocalContext.current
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
                    stringResource(R.string.player_tech_info_title),
                    color = overlay.primaryContent,
                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Box(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.focusRequester(closeFocusRequester).tvFocusHighlight(),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.player_cd_close),
                        tint = overlay.primaryContent,
                    )
                }
            }
            InfoGroup(stringResource(R.string.player_tech_group_video), isTv) {
                InfoRow(stringResource(R.string.player_tech_engine), mediaInfo.engineKind.displayName, isTv)
                InfoRow(stringResource(R.string.player_tech_codec), mediaInfo.videoCodec, isTv)
                InfoRow(stringResource(R.string.player_tech_resolution), "${mediaInfo.width}x${mediaInfo.height}", isTv)
                val fpsVal = liveStats.fps ?: mediaInfo.fps
                if (fpsVal > 0.0) InfoRow(stringResource(R.string.player_tech_fps), "%.2f".format(fpsVal), isTv)
                if (mediaInfo.videoBitrate > 0) {
                    InfoRow(stringResource(R.string.player_tech_bitrate), "${mediaInfo.videoBitrate / 1000} kbps", isTv)
                }
                liveStats.droppedFrames?.let {
                    if (it > 0) InfoRow(stringResource(R.string.player_tech_dropped_frames), "$it", isTv)
                }
                if (mediaInfo.rotation != 0) InfoRow(stringResource(R.string.player_tech_rotation), "${mediaInfo.rotation}°", isTv)
                mediaInfo.hdrInfo?.let { InfoRow("HDR", it.resolveDisplayBadgeLabel(context), isTv) }
            }
            InfoGroup(stringResource(R.string.player_tech_group_audio), isTv) {
                InfoRow(stringResource(R.string.player_tech_codec), mediaInfo.audioCodec, isTv)
                if (mediaInfo.audioSampleRate > 0) {
                    InfoRow(stringResource(R.string.player_tech_sample_rate), "${mediaInfo.audioSampleRate} Hz", isTv)
                }
                if (mediaInfo.audioChannels > 0) {
                    InfoRow(stringResource(R.string.player_tech_channels), "${mediaInfo.audioChannels}", isTv)
                }
                if (mediaInfo.audioBitrate > 0) {
                    InfoRow(stringResource(R.string.player_tech_bitrate), "${mediaInfo.audioBitrate / 1000} kbps", isTv)
                }
                InfoRow(
                    stringResource(R.string.player_tech_passthrough),
                    stringResource(
                        if (mediaInfo.audioPassthroughActive) {
                            R.string.player_tech_passthrough_hdmi
                        } else {
                            R.string.player_tech_passthrough_pcm
                        },
                    ),
                    isTv,
                )
            }
            InfoGroup(stringResource(R.string.player_tech_group_decode), isTv) {
                InfoRow(
                    stringResource(R.string.player_tech_decoder),
                    mediaInfo.decoderName ?: mediaInfo.hwdecCurrent ?: "—",
                    isTv,
                )
                InfoRow(
                    stringResource(R.string.player_tech_decode_mode),
                    stringResource(
                        if (mediaInfo.isHardwareDecoded) {
                            R.string.player_tech_decode_hw
                        } else {
                            R.string.player_tech_decode_sw
                        },
                    ),
                    isTv,
                )
            }
            InfoGroup(stringResource(R.string.player_tech_group_render), isTv) {
                InfoRow(stringResource(R.string.player_tech_renderer), mediaInfo.vo ?: "—", isTv)
                InfoRow(stringResource(R.string.player_tech_gpu_api), mediaInfo.gpuApi ?: "—", isTv)
                liveStats.cacheSeconds?.let { InfoRow(stringResource(R.string.player_tech_buffer), "%.1f s".format(it), isTv) }
            }
            InfoGroup(stringResource(R.string.player_tech_group_status), isTv) {
                InfoRow(stringResource(R.string.player_tech_speed), "${state.rate}x", isTv)
                InfoRow(stringResource(R.string.player_tech_volume), "$systemVolumePct%", isTv)
                liveStats.avSyncMs?.let { InfoRow(stringResource(R.string.player_tech_av_sync), "%+.0f ms".format(it), isTv) }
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
    onSelectSleepTimer: (SleepTimerMode) -> Unit = {},
    onSeekToChapter: (ChapterInfo) -> Unit,
    onCaptureScreenshot: () -> Unit,
    onToggleInfo: () -> Unit,
    onDismiss: () -> Unit,
    isTv: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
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
                Text(
                    stringResource(R.string.player_more_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                if (useRightDrawer) {
                    IconButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.player_cd_close))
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
                            stringResource(R.string.player_more_extensions),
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
                        stringResource(R.string.player_more_aspect_ratio),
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
                                        text = stringResource(mode.labelRes),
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

                item(key = "more-sleep-header") {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    val activeSleepBadge = formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.player_more_sleep_timer),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (activeSleepBadge != null) {
                            Text(
                                text = activeSleepBadge,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                item(key = "more-sleep-row") {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        SleepTimerMode.entries.forEach { mode ->
                            val selected = uiModel.sleepTimerMode == mode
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
                                    .tvFocusHighlight(shape = UvUShapes.small)
                                    .clip(UvUShapes.small)
                                    .clickable { onSelectSleepTimer(mode) },
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 2.dp)) {
                                    Text(
                                        text = stringResource(mode.labelRes),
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
                        label = stringResource(
                            if (uiModel.screenshotInProgress) {
                                R.string.player_more_screenshot_busy
                            } else {
                                R.string.player_more_screenshot
                            },
                        ),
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
                        label = stringResource(
                            if (uiModel.showInfoPanel) {
                                R.string.player_more_hide_info
                            } else {
                                R.string.player_more_show_info
                            },
                        ),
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
                            stringResource(R.string.player_more_chapters, uiModel.chapters.size),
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
            val unlockText = stringResource(R.string.player_btn_unlock)
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = unlockText,
                tint = UvUDesignTokens.overlay.primaryContent,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = unlockText,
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

internal data class SubtitleColorPreset(
    val hex: String,
    @param:StringRes val labelRes: Int,
    val previewColor: Color,
)

internal val SUBTITLE_COLOR_PRESETS = listOf(
    SubtitleColorPreset("#FFFFFFFF", R.string.player_sub_color_white, Color(0xFFFFFFFF)),
    SubtitleColorPreset("#FFFFEB3B", R.string.player_sub_color_yellow, Color(0xFFFFEB3B)),
    SubtitleColorPreset("#FFD8DCE3", R.string.player_sub_color_light_gray, Color(0xFFD8DCE3)),
    SubtitleColorPreset("#FF80DEEA", R.string.player_sub_color_cyan, Color(0xFF80DEEA)),
)

internal fun formatSubtitlePositionLabel(context: Context, pos: Int): String = when (pos.coerceIn(0, 100)) {
    100 -> context.localizedStringOrFallback(R.string.player_sub_pos_bottom, "Bottom")
    0 -> context.localizedStringOrFallback(R.string.player_sub_pos_top, "Top")
    else -> "${pos.coerceIn(0, 100)}%"
}

internal fun formatSubtitlePositionLabel(pos: Int): String = when (pos.coerceIn(0, 100)) {
    100 -> "Bottom"
    0 -> "Top"
    else -> "${pos.coerceIn(0, 100)}%"
}

@Composable
internal fun SubtitleColorSwatchRow(
    selectedHex: String,
    onSelectHex: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.player_sub_color_title), style = MaterialTheme.typography.bodyMedium)
        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SUBTITLE_COLOR_PRESETS.forEach { preset ->
                val selected = selectedHex.equals(preset.hex, ignoreCase = true)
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
                        .tvFocusHighlight(shape = UvUShapes.small)
                        .clip(UvUShapes.small)
                        .clickable { onSelectHex(preset.hex) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(preset.previewColor),
                        )
                        Text(
                            text = stringResource(preset.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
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
    onPickSubtitle: (() -> Unit)?,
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
    subColor: String = "#FFFFFFFF",
    onSubColorChange: (String) -> Unit = {},
    subPosition: Int = 100,
    onSubPositionChange: (Int) -> Unit = {},
    subBackgroundBox: Boolean = false,
    onSubBackgroundBoxChange: (Boolean) -> Unit = {},
    subStyleOverride: String = "no",
    onSubStyleOverrideChange: (String) -> Unit = {},
    secondarySubName: String? = null,
    onPickSecondarySubtitle: (() -> Unit)? = null,
    onClearSecondarySubtitle: (() -> Unit)? = null,
    secondarySubPosition: Int = 0,
    onSecondarySubPositionChange: (Int) -> Unit = {},
    secondarySubScale: Float = 0.85f,
    onSecondarySubScaleChange: (Float) -> Unit = {},
    subDelaySec: Double = 0.0,
    onAdjustSubDelay: (Double) -> Unit = {},
    onResetSubDelay: () -> Unit = {},
    audioDelayMs: Long = 0L,
    onAdjustAudioDelayMs: (Long) -> Unit = {},
    onResetAudioDelayMs: () -> Unit = {},
    audioVolumeBoostPercent: Int = 100,
    onAudioVolumeBoostChange: (Int) -> Unit = {},
    nightAudioDrc: Boolean = false,
    onNightAudioDrcChange: (Boolean) -> Unit = {},
    audioPassthroughActive: Boolean = false,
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
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    var pane by remember(initialPane) { mutableStateOf(initialPane) }
    var subAppearanceExpanded by remember { mutableStateOf(false) }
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
            PlayerSettingsPane.SUBTITLE to R.string.player_settings_tab_subtitle,
            PlayerSettingsPane.AUDIO to R.string.player_settings_tab_audio,
            PlayerSettingsPane.SPEED to R.string.player_settings_tab_speed,
            PlayerSettingsPane.VIDEO to R.string.player_settings_tab_video,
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
                                label = stringResource(R.string.player_sub_off),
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
                                label = trackLabel(context, track),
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
                                stringResource(R.string.player_sub_empty),
                                Modifier.padding(spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (onPickSiblingSubtitle != null || onPickSubtitle != null) {
                        item(key = "sub-pick-row") {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth().focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (onPickSiblingSubtitle != null) {
                                    OutlinedButton(
                                        onClick = onPickSiblingSubtitle,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(
                                                if (subtitles.isEmpty()) Modifier.focusRequester(firstContentFocusRequester)
                                                else Modifier,
                                            )
                                            .tvFocusHighlight(),
                                    ) {
                                        Text(
                                            stringResource(
                                                if (onPickSubtitle != null) {
                                                    R.string.player_sub_pick_folder_short
                                                } else {
                                                    R.string.player_sub_pick_folder_full
                                                },
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                                if (onPickSubtitle != null) {
                                    OutlinedButton(
                                        onClick = onPickSubtitle,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(
                                                if (subtitles.isEmpty() && onPickSiblingSubtitle == null) {
                                                    Modifier.focusRequester(firstContentFocusRequester)
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            .tvFocusHighlight(),
                                    ) {
                                        Text(stringResource(R.string.player_sub_pick_local), maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                    if (onPickSecondarySubtitle != null) {
                        item(key = "sub-secondary-row") {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth().focusGroup(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        stringResource(R.string.player_sub_secondary_title),
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    Text(
                                        text = secondarySubName ?: stringResource(R.string.player_sub_secondary_off),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (secondarySubName != null) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = UvUShapes.small,
                                    modifier = Modifier
                                        .height(34.dp)
                                        .tvFocusHighlight(shape = UvUShapes.small)
                                        .clip(UvUShapes.small)
                                        .clickable(onClick = onPickSecondarySubtitle),
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (secondarySubName != null) {
                                                    R.string.player_sub_secondary_change
                                                } else {
                                                    R.string.player_sub_secondary_pick
                                                },
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                                if (secondarySubName != null && onClearSecondarySubtitle != null) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                                        shape = UvUShapes.small,
                                        modifier = Modifier
                                            .height(34.dp)
                                            .tvFocusHighlight(shape = UvUShapes.small)
                                            .clip(UvUShapes.small)
                                            .clickable(onClick = onClearSecondarySubtitle),
                                    ) {
                                        Box(
                                            modifier = Modifier.padding(horizontal = 10.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.player_sub_secondary_clear),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (secondarySubName != null) {
                            item(key = "sub-secondary-pos") {
                                UvUDeferredSliderRow(
                                    title = stringResource(R.string.player_sub_secondary_pos),
                                    valueLabel = { formatSubtitlePositionLabel(context, it.toInt()) },
                                    value = secondarySubPosition.coerceIn(0, 100).toFloat(),
                                    valueRange = 0f..100f,
                                    steps = 19,
                                    onCommitValue = { onSecondarySubPositionChange(it.toInt()) },
                                    isTv = isTv,
                                )
                            }
                            if (!isTv && activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MEDIA3) {
                                item(key = "sub-secondary-scale") {
                                    UvUDeferredSliderRow(
                                        title = stringResource(R.string.player_sub_secondary_scale),
                                        valueLabel = { "${(it * 100).toInt()}%" },
                                        value = secondarySubScale.coerceIn(0.5f, 1.5f),
                                        valueRange = 0.5f..1.5f,
                                        steps = 9,
                                        onCommitValue = onSecondarySubScaleChange,
                                        isTv = false,
                                    )
                                }
                            }
                        }
                    }
                    item(key = "sub-delay") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text(stringResource(R.string.player_sub_delay_title), style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.height(6.dp))
                        val delayLabel = if (abs(subDelaySec) < 0.05) {
                            "0.0s"
                        } else {
                            java.lang.String.format(java.util.Locale.US, "%+.1fs", subDelaySec)
                        }
                        val primaryDelayRow = if (isTv) {
                            // TV 严控焦点数：单行 5 步兼顾粗调与微调
                            listOf(
                                "-5s" to { onAdjustSubDelay(-5.0) },
                                "-0.5s" to { onAdjustSubDelay(-0.5) },
                                delayLabel to onResetSubDelay,
                                "+0.5s" to { onAdjustSubDelay(0.5) },
                                "+5s" to { onAdjustSubDelay(5.0) },
                            )
                        } else {
                            listOf(
                                "-0.5s" to { onAdjustSubDelay(-0.5) },
                                "-0.1s" to { onAdjustSubDelay(-0.1) },
                                delayLabel to onResetSubDelay,
                                "+0.1s" to { onAdjustSubDelay(0.1) },
                                "+0.5s" to { onAdjustSubDelay(0.5) },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            primaryDelayRow.forEachIndexed { idx, (label, action) ->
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
                        if (!isTv) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    "-5s" to { onAdjustSubDelay(-5.0) },
                                    "-2s" to { onAdjustSubDelay(-2.0) },
                                    "+2s" to { onAdjustSubDelay(2.0) },
                                    "+5s" to { onAdjustSubDelay(5.0) },
                                ).forEach { (label, action) ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        shape = UvUShapes.small,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                            .clip(UvUShapes.small)
                                            .clickable(onClick = action),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "sub-appearance-foldout") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        val posSummary = formatSubtitlePositionLabel(context, subPosition)
                        val boxSummary = if (subBackgroundBox) stringResource(R.string.player_sub_box_badge) else ""
                        UvUAdvancedFoldout(
                            title = stringResource(R.string.player_sub_appearance_title),
                            summary = "${"%.1fx".format(scale)} · $posSummary$boxSummary",
                            expanded = subAppearanceExpanded,
                            onToggle = { subAppearanceExpanded = !subAppearanceExpanded },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                UvUDeferredSliderRow(
                                    title = stringResource(R.string.player_sub_scale),
                                    valueLabel = { "%.1fx".format(it) },
                                    value = scale.coerceIn(0.5f, 2.5f),
                                    valueRange = 0.5f..2.5f,
                                    onCommitValue = onScaleChange,
                                    isTv = isTv,
                                )
                                UvUDeferredSliderRow(
                                    title = stringResource(R.string.player_sub_vertical_pos),
                                    valueLabel = { formatSubtitlePositionLabel(context, it.toInt()) },
                                    value = subPosition.coerceIn(0, 100).toFloat(),
                                    valueRange = 0f..100f,
                                    steps = 19,
                                    onCommitValue = { onSubPositionChange(it.toInt()) },
                                    isTv = isTv,
                                )
                                SubtitleColorSwatchRow(
                                    selectedHex = subColor,
                                    onSelectHex = onSubColorChange,
                                )
                                UvUSwitchRow(
                                    title = stringResource(R.string.player_sub_background_box),
                                    checked = subBackgroundBox,
                                    onCheckedChange = onSubBackgroundBoxChange,
                                    horizontalPadding = 0.dp,
                                    verticalPadding = 4.dp,
                                )
                                UvUDeferredSliderRow(
                                    title = stringResource(R.string.player_sub_border),
                                    valueLabel = { "%.1f".format(it) },
                                    value = borderSize.coerceIn(0f, 5f),
                                    valueRange = 0f..5f,
                                    onCommitValue = onBorderChange,
                                    isTv = isTv,
                                )
                                UvUSwitchRow(
                                    title = stringResource(R.string.player_sub_bold),
                                    checked = bold,
                                    onCheckedChange = onBoldChange,
                                    horizontalPadding = 0.dp,
                                    verticalPadding = 4.dp,
                                )
                                if (showHdrBrightnessSlider) {
                                    UvUDeferredSliderRow(
                                        title = stringResource(
                                            if (hasExtensions) {
                                                R.string.player_sub_hdr_brightness_ext
                                            } else {
                                                R.string.player_sub_hdr_brightness
                                            },
                                        ),
                                        valueLabel = { "${"%.0f%%".format(it * 100)}" },
                                        value = hdrOverlayBrightness.coerceIn(0.4f, 1.0f),
                                        valueRange = 0.4f..1.0f,
                                        onCommitValue = onHdrOverlayBrightnessChange,
                                        isTv = isTv,
                                    )
                                }
                                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                                Text(
                                    stringResource(R.string.player_sub_ass_override_title),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                PlaybackOptionDescriptors.subtitleStyleOverrideOptions.forEach { option ->
                                    UvURadioRow(
                                        label = stringResource(option.labelRes),
                                        selected = subStyleOverride == option.value,
                                        onSelect = { onSubStyleOverrideChange(option.value) },
                                        horizontalPadding = 0.dp,
                                        verticalPadding = 4.dp,
                                        boldWhenSelected = true,
                                    )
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
                                stringResource(R.string.player_audio_empty),
                                Modifier.padding(spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    itemsIndexed(audioTracks, key = { _, it -> "aud-${it.id}" }) { idx, track ->
                        UvURadioRow(
                            label = trackLabel(context, track),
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
                        Text(stringResource(R.string.player_audio_delay_title), style = MaterialTheme.typography.labelLarge)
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
                    if (audioPassthroughActive) {
                        item(key = "aud-passthrough-hint") {
                            Text(
                                text = stringResource(
                                    if (audioDelayMs != 0L) {
                                        R.string.player_audio_passthrough_hint_delay
                                    } else {
                                        R.string.player_audio_passthrough_hint
                                    },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    item(key = "aud-volume-boost") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        UvUDeferredSliderRow(
                            title = stringResource(R.string.player_audio_volume_boost),
                            valueLabel = { "${it.toInt()}%" },
                            value = audioVolumeBoostPercent.coerceIn(100, 200).toFloat(),
                            valueRange = 100f..200f,
                            steps = 9,
                            onCommitValue = { onAudioVolumeBoostChange(it.toInt()) },
                            isTv = isTv,
                        )
                    }
                    item(key = "aud-night-drc") {
                        UvUSwitchRow(
                            title = stringResource(R.string.player_audio_night_drc),
                            subtitle = stringResource(R.string.player_audio_night_drc_subtitle),
                            checked = nightAudioDrc,
                            onCheckedChange = onNightAudioDrcChange,
                            horizontalPadding = 0.dp,
                            verticalPadding = 6.dp,
                        )
                    }
                    if (activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                        item(key = "ao-header") {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            Text(
                                stringResource(R.string.player_audio_output_mpv_title),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        items(
                            PlaybackOptionDescriptors.audioOutputOptions,
                            key = { "ao-${it.value}" },
                        ) { option ->
                            UvURadioRow(
                                label = stringResource(option.labelRes),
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
                            stringResource(R.string.player_speed_title),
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
                        Text(stringResource(R.string.player_video_aspect_title), style = MaterialTheme.typography.labelLarge)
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
                                            text = stringResource(mode.labelRes),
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
                            val targetLabel = stringResource(
                                if (targetEngine == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                                    R.string.player_video_switch_mpv
                                } else {
                                    R.string.player_video_switch_media3
                                },
                            )
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            Text(
                                text = stringResource(R.string.player_video_current_engine, activeEngineKind.displayName),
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
                                text = stringResource(R.string.player_video_switch_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    if (activeEngineKind == io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind.MPV) {
                        item(key = "hwdec-header") {
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            Text(
                                stringResource(R.string.player_video_hwdec_mpv_title),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        items(
                            PlaybackOptionDescriptors.hwdecOptions,
                            key = { "hw-${it.value}" },
                        ) { option ->
                            UvURadioRow(
                                label = stringResource(option.labelRes),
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
                    Text(
                        stringResource(R.string.player_settings_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.player_cd_close))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    paneEntries.forEach { (tabPane, labelRes) ->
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
                                    text = stringResource(labelRes),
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
                Text(
                    stringResource(R.string.player_settings_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(spacing.md))
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(spacing.md)) {
                    Column(
                        Modifier.width(104.dp).fillMaxHeight().focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(spacing.sm),
                    ) {
                        paneEntries.forEach { (tabPane, labelRes) ->
                            SettingsPaneButton(
                                text = stringResource(labelRes),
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

internal fun trackLabel(context: Context, track: TrackInfo): String = buildTrackLabel(
    track = track,
    externalLabel = context.localizedStringOrFallback(R.string.player_track_external, "External"),
    fallbackTrackLabel = { id -> context.localizedStringOrFallback(R.string.player_track_fallback, "Track $id", id) },
)

internal fun trackLabel(track: TrackInfo): String = buildTrackLabel(
    track = track,
    externalLabel = "External",
    fallbackTrackLabel = { id -> "Track $id" },
)

private fun buildTrackLabel(
    track: TrackInfo,
    externalLabel: String,
    fallbackTrackLabel: (Int) -> String,
): String = buildString {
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
        append(externalLabel)
    }
    if (isEmpty()) append(fallbackTrackLabel(track.id))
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
                text = stringResource(R.string.player_auto_next_countdown, secondsLeft),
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
                    Text(stringResource(R.string.player_btn_cancel))
                }
                FilledTonalButton(
                    onClick = onPlayNow,
                    modifier = Modifier
                        .focusRequester(playNowFocusRequester)
                        .tvFocusHighlight(),
                ) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.player_auto_next_play_now))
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
    val context = LocalContext.current
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    val (title, hint) = friendlyError(context, error)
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
                        Text(stringResource(R.string.player_btn_back))
                    }
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .focusRequester(retryFocusRequester)
                            .tvFocusHighlight(),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.player_btn_retry))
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
                        Text(stringResource(R.string.player_err_try_engine, alternateEngineLabel))
                    }
                }
            }
        }
    }
}

internal fun friendlyError(context: Context, error: String): Pair<String, String?> {
    MediaSourceRegistry.allProviders().firstNotNullOfOrNull { it.formatPlaybackError(context, error) }?.let { return it }
    return resolveFriendlyError(
        error = error,
        str = { resId, fallback -> context.localizedStringOrFallback(resId, fallback) },
    )
}

internal fun friendlyError(error: String): Pair<String, String?> {
    MediaSourceRegistry.allProviders().firstNotNullOfOrNull { it.formatPlaybackError(error) }?.let { return it }
    return resolveFriendlyError(
        error = error,
        str = { _, fallback -> fallback },
    )
}

private inline fun resolveFriendlyError(
    error: String,
    str: (resId: Int, fallback: String) -> String,
): Pair<String, String?> {
    val e = error.lowercase()
    return when {
        "unreachable" in e || "network" in e || "timed out" in e || "timeout" in e || "网络" in e || "超时" in e ->
            str(R.string.player_err_network_title, "Network connection failed") to
                str(R.string.player_err_network_hint, "Check your network or whether the server is reachable")
        "permission" in e || "401" in e || "403" in e || "unauthorized" in e || "forbidden" in e ||
            "access denied" in e || "denied access" in e || "拒绝访问" in e || "认证失败" in e ->
            str(R.string.player_err_permission_title, "Access denied") to
                str(R.string.player_err_permission_hint, "Incorrect credentials, or the server refused access to this file")
        "no such file" in e || "enoent" in e || "找不到文件" in e ->
            str(R.string.player_err_missing_file_title, "Media file not found; it may have been moved or deleted") to
                str(R.string.player_err_missing_file_hint, "Verify the file path or go back and select another file")
        "404" in e || "not found" in e || "文件不存在" in e ->
            str(R.string.player_err_not_found_title, "File not found") to
                str(R.string.player_err_not_found_hint, "The URL has expired or the path is invalid")
        "tls" in e || "certificate" in e || "ssl" in e || "handshake" in e || "证书" in e ->
            str(R.string.player_err_tls_title, "HTTPS certificate verification failed") to
                str(
                    R.string.player_err_tls_hint,
                    "Enable self-signed HTTPS certificates under Media Sources → Edit WebDAV connection, then retry",
                )
        "loading failed" in e || "failed to open" in e || "解封装失败" in e || "打开失败" in e ->
            str(R.string.player_err_load_failed_title, "Unable to load video") to
                str(R.string.player_err_load_failed_hint, "Unsupported format, expired link, or server rejected the request")
        "mpv create failed" in e || "failed to create compatibility engine" in e || "无法创建兼容内核" in e ->
            str(R.string.player_err_engine_init_title, "Playback engine failed to start") to
                str(
                    R.string.player_err_engine_init_hint,
                    "Try restarting the app. If this persists, enable logs to report the issue.",
                )
        else -> str(R.string.player_err_generic_title, "Playback failed") to null
    }
}
