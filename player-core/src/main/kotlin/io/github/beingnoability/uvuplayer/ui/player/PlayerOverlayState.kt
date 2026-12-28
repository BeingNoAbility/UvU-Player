package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.runtime.Immutable
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs

/** 协议中立的进度条密度曲线不可变包装（基于内容比较，保证 Compose 重组稳定性且空数组零开销）。 */
@Immutable
internal class TimelineDensityCurve(val buckets: FloatArray) {
    val isEmpty: Boolean get() = buckets.isEmpty()

    override fun equals(other: Any?): Boolean =
        this === other || (other is TimelineDensityCurve && buckets.contentEquals(other.buckets))

    override fun hashCode(): Int = buckets.contentHashCode()

    companion object {
        val EMPTY = TimelineDensityCurve(FloatArray(0))
    }
}

/** 宿主层互斥模态窗口类型（同一时刻最多激活一种）。 */
internal enum class HostPlayerModalKind {
    NONE,
    SETTINGS,
    EPISODE_QUEUE,
    SIBLING_SUBS,
    MORE_ACTIONS,
    SIDE_DRAWER,
}

/**
 * 分层正交播放器覆盖层状态：
 * - [hostModal] 承载宿主互斥模态（设置、选集、同目录字幕、更多操作抽屉、扩展侧边抽屉）；
 * - [showInfoPanel] 独立正交，可与设置抽屉并存钉选；
 * - [hasExtensionModal] 派生自各扩展会话控制器，允许叠在 [HostPlayerModalKind.SIDE_DRAWER] 之上；
 * - [hasPlaybackError] 派生自有效播放错误。
 */
@Immutable
internal data class PlayerOverlayState(
    val hostModal: HostPlayerModalKind = HostPlayerModalKind.NONE,
    val activeSideDrawerExtId: String? = null,
    val showInfoPanel: Boolean = false,
    val hasExtensionModal: Boolean = false,
    val hasAutoNextCountdown: Boolean = false,
    val hasSkipSegmentPill: Boolean = false,
    val hasPlaybackError: Boolean = false,
) {
    val hasNonInfoModal: Boolean
        get() = hostModal != HostPlayerModalKind.NONE ||
            hasExtensionModal ||
            hasAutoNextCountdown ||
            hasPlaybackError

    val hasAnyModal: Boolean
        get() = hasNonInfoModal || showInfoPanel

    val hasCloseableOverlay: Boolean
        get() = hasAnyModal || hasSkipSegmentPill

    val infoPanelOnlyOpen: Boolean
        get() = showInfoPanel && !hasNonInfoModal
}

/** 顶层覆盖层关闭仲裁动作，供系统返回键、预测返回与遥控器 Back/Escape/Menu 唯一复用。 */
internal enum class TopOverlayCloseAction {
    CLOSE_EXTENSION_MODAL,
    CLOSE_SIDE_DRAWER,
    CLOSE_INFO_PANEL,
    CLOSE_SETTINGS,
    CLOSE_EPISODE_QUEUE,
    CLOSE_SIBLING_SUBS,
    CLOSE_MORE_ACTIONS,
    CLOSE_AUTO_NEXT_COUNTDOWN,
    DISMISS_SKIP_SEGMENT_PILL,
    CLOSE_PLAYBACK_ERROR,
    NONE,
}

/**
 * 严格按层叠顺序仲裁最顶层待关闭对象：
 * `ExtensionModal → SideDrawer → InfoPanel → HostModal → AutoNextCountdown → SkipSegmentPill → PlaybackError`。
 * 当 SideDrawer 内弹出扩展弹窗（如条目选择或手动匹配弹窗）时，只关闭弹窗而保留原抽屉与滚位。
 */
internal fun resolveTopOverlayCloseAction(state: PlayerOverlayState): TopOverlayCloseAction = when {
    state.hasExtensionModal -> TopOverlayCloseAction.CLOSE_EXTENSION_MODAL
    state.hostModal == HostPlayerModalKind.SIDE_DRAWER || state.activeSideDrawerExtId != null ->
        TopOverlayCloseAction.CLOSE_SIDE_DRAWER
    state.showInfoPanel -> TopOverlayCloseAction.CLOSE_INFO_PANEL
    state.hostModal == HostPlayerModalKind.SETTINGS -> TopOverlayCloseAction.CLOSE_SETTINGS
    state.hostModal == HostPlayerModalKind.EPISODE_QUEUE -> TopOverlayCloseAction.CLOSE_EPISODE_QUEUE
    state.hostModal == HostPlayerModalKind.SIBLING_SUBS -> TopOverlayCloseAction.CLOSE_SIBLING_SUBS
    state.hostModal == HostPlayerModalKind.MORE_ACTIONS -> TopOverlayCloseAction.CLOSE_MORE_ACTIONS
    state.hasAutoNextCountdown -> TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN
    state.hasSkipSegmentPill -> TopOverlayCloseAction.DISMISS_SKIP_SEGMENT_PILL
    state.hasPlaybackError -> TopOverlayCloseAction.CLOSE_PLAYBACK_ERROR
    else -> TopOverlayCloseAction.NONE
}

internal enum class PlayerSettingsPane { SUBTITLE, AUDIO, SPEED, VIDEO }

@Immutable
internal data class PlayerControlsUiModel(
    val isTv: Boolean,
    val showControls: Boolean,
    val hasAnyModal: Boolean,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val playTitle: String,
    val showInfoPanel: Boolean,
    val screenshotEnabled: Boolean,
    val screenshotInProgress: Boolean,
    val isPortraitCompanion: Boolean,
    val portraitFullscreenRequested: Boolean,
    val longPressSpeed: Float,
    val visibleExtensionActions: List<ControlBarActionSlotItem>,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val hasPreviousEpisode: Boolean = false,
    val hasNextEpisode: Boolean = false,
    val chapters: List<ChapterInfo> = emptyList(),
    val videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val activeVideoZoom: Float = 1f,
    val isScreenLocked: Boolean = false,
    val sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF,
    val sleepTimerRemainingSec: Int? = null,
    val timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
    val abLoopState: AbLoopState = AbLoopState.Off,
    val folderPrefs: FolderPlaybackPrefs? = null,
    val canPersistFolderPrefs: Boolean = false,
    val autoSkipIntro: Boolean = false,
    val autoSkipOutro: Boolean = false,
    val canAuthorizeExternalLocalFolder: Boolean = false,
) {
    val hasEpisodeQueue: Boolean
        get() = queueSize > 1
}

internal fun shouldShowAuthorizeExternalLocalFolder(
    hasQueue: Boolean,
    sourceKind: MediaSourceKind?,
    contentUri: String?,
    hasOpenDocumentTreeHandler: Boolean,
): Boolean = !hasQueue &&
    sourceKind == MediaSourceKind.EXTERNAL &&
    contentUri?.startsWith("content://", ignoreCase = true) == true &&
    hasOpenDocumentTreeHandler

@Immutable
internal data class PlayerControlCallbacks(
    val onBack: () -> Unit,
    val onPlayPause: () -> Unit,
    val onSeek: (Long) -> Unit,
    val onSeekByDelta: (Long) -> Unit,
    val onSliderDraggingChange: (Boolean) -> Unit,
    val onCaptureScreenshot: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenSettingsPane: (PlayerSettingsPane) -> Unit = { onOpenSettings() },
    val onOpenMoreActions: () -> Unit = {},
    val onToggleInfo: () -> Unit,
    val onOpenEpisodeQueue: (() -> Unit)?,
    val onPreviousEpisode: (() -> Unit)? = null,
    val onNextEpisode: (() -> Unit)? = null,
    val onToggleFullscreen: (() -> Unit)?,
    val onToggleScreenLock: () -> Unit = {},
    val onResetPinchZoom: () -> Unit = {},
    val onSelectVideoAspectMode: (VideoAspectMode) -> Unit = {},
    val onSelectSleepTimer: (SleepTimerMode) -> Unit = {},
    val onSeekToChapter: (ChapterInfo) -> Unit = {},
    val onAutoSkipIntroChange: (Boolean) -> Unit = {},
    val onAutoSkipOutroChange: (Boolean) -> Unit = {},
    val onMarkFolderIntroEnd: () -> Unit = {},
    val onMarkFolderOutroStart: () -> Unit = {},
    val onClearFolderSkipPrefs: () -> Unit = {},
    val onSetAbLoopPointA: () -> Unit = {},
    val onSetAbLoopPointB: () -> Unit = {},
    val onClearAbLoop: () -> Unit = {},
    val onAuthorizeExternalLocalFolder: () -> Unit = {},
    val onTriggerExtensionAction: (ControlBarActionSlotItem) -> Unit,
    val onRenewControlsDeadline: (Boolean) -> Unit,
    val onExtensionMenuExpandedChange: (Boolean) -> Unit,
)
