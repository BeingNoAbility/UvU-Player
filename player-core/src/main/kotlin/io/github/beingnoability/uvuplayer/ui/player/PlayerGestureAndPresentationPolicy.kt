package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Comment
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction

internal enum class PlayerPresentation { PORTRAIT_COMPANION, FULLSCREEN }

/** 横屏进入来源：区分纯净版自动横屏与用户手动点全屏，供返回键决定直接退出还是退回竖屏。 */
internal enum class LandscapeEntrySource { NONE, AUTO_WIDE, USER_FULLSCREEN }

internal enum class PlayerGestureIntent { TAP, DOUBLE_TAP, HORIZONTAL_DRAG, VERTICAL_DRAG, LONG_PRESS }

internal enum class PlayerGestureOwner { SINGLE, TRANSFORM }

internal const val PORTRAIT_LAYOUT_SETTLEMENT_TIMEOUT_MS: Long = 800L
internal const val AUTO_LANDSCAPE_ROTATION_GRACE_MS: Long = 350L

internal data class AutoLandscapeDecisionInput(
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val autoLandscapeForWideVideo: Boolean,
    val anyPortraitCompanion: Boolean,
    val userManuallyToggledOrientation: Boolean,
    val isPortraitOrientation: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val alreadyAppliedForEpisode: Boolean,
    val extensionsReady: Boolean = true,
)

internal data class PortraitLayoutSettlementInput(
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val isPortraitOrientation: Boolean,
    val fullscreenRequested: Boolean,
    val effectiveError: String?,
    val settledForLaunch: Boolean,
    val hasPotentialPortraitCompanion: Boolean,
    val autoLandscapeForWideVideo: Boolean,
    val extensionsReady: Boolean,
    val launchSessionGeneration: Long,
    val videoWidth: Int,
    val videoHeight: Int,
    val playbackStatus: PlaybackStatus,
    val hasVideoTrack: Boolean,
    val hasAudioTrack: Boolean,
    val durationMs: Long,
    val isPreparing: Boolean = false,
)

/** 是否需启用手机竖屏首帧布局稳定门控（TV / PiP / 横屏打开 / 手动全屏 / 纯净版关闭自动横屏均 0 延迟直放）。 */
internal fun shouldGatePortraitInitialLayout(input: PortraitLayoutSettlementInput): Boolean =
    !input.isTv &&
        !input.isInPipMode &&
        input.isPortraitOrientation &&
        !input.fullscreenRequested &&
        input.effectiveError == null &&
        !input.settledForLaunch &&
        (input.hasPotentialPortraitCompanion || input.autoLandscapeForWideVideo || !input.extensionsReady)

/** 首帧门控是否已拿到足够信号可一次性锁定最终布局（视频宽高就绪、纯音频秒出、报错或已离开竖屏）。 */
internal fun isPortraitLayoutReadyToSettle(input: PortraitLayoutSettlementInput): Boolean {
    if (input.effectiveError != null) return true
    if (!input.isPortraitOrientation || input.isTv || input.isInPipMode || input.fullscreenRequested) return true
    if (input.launchSessionGeneration <= 0L || !input.extensionsReady || input.isPreparing) return false
    if (input.videoWidth > 0 && input.videoHeight > 0) return true
    val mediaReady = input.playbackStatus == PlaybackStatus.READY ||
        input.playbackStatus == PlaybackStatus.PLAYING ||
        input.playbackStatus == PlaybackStatus.PAUSED ||
        input.playbackStatus == PlaybackStatus.ENDED
    return mediaReady && !input.hasVideoTrack && (input.hasAudioTrack || input.durationMs > 0L)
}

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
    ) {
        return false
    }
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
internal fun shouldAutoEnterLandscapeForWideVideo(input: AutoLandscapeDecisionInput): Boolean =
    !input.isTv &&
        !input.isInPipMode &&
        input.extensionsReady &&
        input.autoLandscapeForWideVideo &&
        !input.anyPortraitCompanion &&
        !input.userManuallyToggledOrientation &&
        input.isPortraitOrientation &&
        input.videoWidth > input.videoHeight &&
        input.videoHeight > 0 &&
        !input.alreadyAppliedForEpisode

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
