package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.ui.debug.PerfMonitorOverlay
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import kotlinx.coroutines.flow.StateFlow

@Immutable
internal data class GlobalOverlaysState(
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val engine: PlaybackEngine,
    val controllers: Map<String, ExtensionSessionController>,
    val effectiveError: String?,
    val showInfoPanel: Boolean,
    val hasBlockingModalForAutoNext: Boolean = false,
    val portraitCompanionCollapsed: Boolean = false,
    val systemVolumePct: Int,
    val perfMonitorOverlay: Boolean,
    val activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    val isTv: Boolean,
)

@Immutable
internal data class GlobalOverlaysCallbacks(
    val onCloseSideDrawer: () -> Unit,
    val onCloseInfoPanel: () -> Unit,
    val onRetry: () -> Unit,
    val onSwitchEngineFromError: ((PlaybackEngineKind) -> Unit)? = null,
    val onTriggerAutoNextNow: () -> Unit = {},
    val onCancelAutoNext: () -> Unit = {},
    val onBack: () -> Unit,
)

@Immutable
internal data class ModalHostState(
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val tracks: TrackList,
    val playTitle: String,
    val playbackEndBehavior: PlaybackEndBehavior,
    val showSettingsSheet: Boolean,
    val settingsInitialPane: PlayerSettingsPane = PlayerSettingsPane.SUBTITLE,
    val showMoreActionsDrawer: Boolean = false,
    val controlsUiModel: PlayerControlsUiModel? = null,
    val mediaInfo: MediaInfo? = null,
    val hasExtensions: Boolean = false,
    val activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    val isTv: Boolean,
)

@Immutable
internal data class ModalHostCallbacks(
    val onPlaybackEndBehaviorChange: (PlaybackEndBehavior) -> Unit,
    val onDismissSettingsSheet: () -> Unit,
    val onDismissMoreActionsDrawer: () -> Unit = {},
    val controlCallbacks: PlayerControlCallbacks? = null,
    val onPickExternalSubtitle: (() -> Unit)?,
    val onPickSecondaryLocalSubtitle: (() -> Unit)? = null,
    val onSwitchSessionEngine: ((PlaybackEngineKind) -> Unit)? = null,
)

/** 顶层全屏全局覆盖层（单层暗色主题隔离，竖屏模式下也拥有完整全屏空间，不被 16:9 视频容器裁剪）。 */
@Composable
internal fun BoxScope.PlayerGlobalOverlays(
    state: GlobalOverlaysState,
    callbacks: GlobalOverlaysCallbacks,
) {
    UvUPlayerOverlayTheme(isTv = state.isTv) {
        val spacing = UvUDesignTokens.spacing
        val sideDrawerCtrl = state.sessionState.activeSideDrawerExtId?.let { state.controllers[it] }
        AnimatedVisibility(
            visible = sideDrawerCtrl != null,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (sideDrawerCtrl != null) {
                TvExtensionSideDrawerHost(
                    isTv = state.isTv,
                    onClose = callbacks.onCloseSideDrawer,
                    modifier = Modifier.fillMaxSize(),
                    drawerPanelModifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                ) {
                    sideDrawerCtrl.SideDrawerContent(
                        isTv = state.isTv,
                        onClose = callbacks.onCloseSideDrawer,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = state.showInfoPanel && state.mediaInfo != null,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            state.mediaInfo?.let { info ->
                TechInfoPanel(
                    mediaInfo = info,
                    state = state.state,
                    systemVolumePct = state.systemVolumePct,
                    engine = state.engine,
                    onClose = callbacks.onCloseInfoPanel,
                    isTv = state.isTv,
                    modifier = Modifier.fillMaxSize(),
                    drawerPanelModifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                )
            }
        }

        state.sessionState.toastMessage?.let { msg ->
            GestureHint(
                text = msg,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
                    .padding(top = spacing.md)
                    .widthIn(max = 380.dp),
            )
        }

        if (state.perfMonitorOverlay) {
            PerfMonitorOverlay(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(
                        WindowInsets.statusBars.union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Start),
                    )
                    .padding(top = spacing.sm, start = spacing.sm),
            )
        }

        PlayerAutoNextAndErrorLayer(state = state, callbacks = callbacks)
    }
}

@Composable
private fun BoxScope.PlayerAutoNextAndErrorLayer(
    state: GlobalOverlaysState,
    callbacks: GlobalOverlaysCallbacks,
) {
    val spacing = UvUDesignTokens.spacing
    val autoNextSec = state.sessionState.autoNextCountdownSec
    if (autoNextSec != null &&
        state.effectiveError == null &&
        !state.showInfoPanel &&
        !state.hasBlockingModalForAutoNext &&
        state.sessionState.activeSideDrawerExtId == null
    ) {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val collapsedDockClearance = if (!state.isTv && !isLandscape && state.portraitCompanionCollapsed) 56.dp else 0.dp
        AutoNextCountdownPill(
            secondsLeft = autoNextSec,
            nextTitle = state.sessionState.autoNextTargetTitle.orEmpty(),
            isTv = state.isTv,
            onPlayNow = callbacks.onTriggerAutoNextNow,
            onCancel = callbacks.onCancelAutoNext,
            modifier = Modifier
                .align(if (state.isTv || isLandscape) Alignment.BottomEnd else Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(
                    start = if (state.isTv) spacing.tvOverscanHorizontal else spacing.lg,
                    end = if (state.isTv) spacing.tvOverscanHorizontal else spacing.lg,
                    top = if (state.isTv) spacing.tvOverscanVertical else spacing.lg,
                    bottom = (if (state.isTv) spacing.tvOverscanVertical else spacing.lg) + collapsedDockClearance,
                ),
        )
    }

    state.effectiveError?.let { err ->
        val targetEngine = if (state.activeEngineKind == PlaybackEngineKind.MEDIA3) {
            PlaybackEngineKind.MPV
        } else {
            PlaybackEngineKind.MEDIA3
        }
        val alternateLabel = stringResource(
            if (targetEngine == PlaybackEngineKind.MPV) R.string.player_engine_mpv_label else R.string.player_engine_media3_label,
        )
        PlaybackErrorOverlay(
            error = err,
            onRetry = callbacks.onRetry,
            onBack = callbacks.onBack,
            alternateEngineLabel = if (callbacks.onSwitchEngineFromError != null) alternateLabel else null,
            onSwitchEngine = callbacks.onSwitchEngineFromError?.let { switchFn -> { switchFn(targetEngine) } },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** 播放器模态层托管：设置抽屉、选集列表、同目录字幕选择器与全部扩展弹窗。 */
@Composable
internal fun PlayerModalHost(
    viewModel: PlayerSessionViewModel,
    state: ModalHostState,
    callbacks: ModalHostCallbacks,
) {
    UvUPlayerOverlayTheme(isTv = state.isTv) {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useRightDrawer = state.isTv || isLandscape

        PlayerSettingsModalLayer(
            viewModel = viewModel,
            state = state,
            callbacks = callbacks,
            useRightDrawer = useRightDrawer,
        )
        PlayerQueueModalLayer(
            viewModel = viewModel,
            state = state,
            callbacks = callbacks,
            useRightDrawer = useRightDrawer,
        )
        PlayerMoreActionsModalLayer(
            state = state,
            callbacks = callbacks,
            useRightDrawer = useRightDrawer,
        )

        if (state.sessionState.showSiblingSubDialog) {
            val forSecondary = state.sessionState.siblingSubDialogForSecondary
            SiblingSubtitleDialog(
                candidates = state.sessionState.siblingSubs,
                playTitle = state.playTitle,
                title = stringResource(
                    if (forSecondary) R.string.player_sibling_sub_secondary_title else R.string.player_sibling_sub_title,
                ),
                emptyMessage = stringResource(
                    if (forSecondary) R.string.player_sibling_sub_secondary_empty else R.string.player_sibling_sub_empty,
                ),
                onPickLocalFile = if (forSecondary) callbacks.onPickSecondaryLocalSubtitle else callbacks.onPickExternalSubtitle,
                onSelect = viewModel::selectSiblingSubtitle,
                onDismiss = { viewModel.setShowSiblingSubDialog(false) },
            )
        }

        state.sessionState.controllers.values.forEach { ctrl ->
            ctrl.OverlayDialogsContent()
        }
    }
}

@Composable
private fun PlayerSettingsModalLayer(
    viewModel: PlayerSessionViewModel,
    state: ModalHostState,
    callbacks: ModalHostCallbacks,
    useRightDrawer: Boolean,
) {
    val session = state.sessionState
    val sheetState = PlayerSettingsSheetState(
        tracks = state.tracks,
        currentSpeed = state.state.rate,
        hwdec = session.currentHwdec,
        audioOutput = session.currentAudioOutput,
        scale = session.subScale,
        borderSize = session.subBorder,
        bold = session.subBold,
        subColor = session.subColor,
        subPosition = session.subPosition,
        subBackgroundBox = session.subBackgroundBox,
        subStyleOverride = session.subStyleOverride,
        secondarySubName = session.secondarySubName,
        secondarySubPosition = session.secondarySubPosition,
        secondarySubScale = session.secondarySubScale,
        subDelaySec = session.subDelaySec,
        audioDelayMs = session.audioDelayMs,
        audioVolumeBoostPercent = session.audioVolumeBoostPercent,
        nightAudioDrc = session.nightAudioDrc,
        audioPassthroughActive = state.mediaInfo?.audioPassthroughActive == true,
        showHdrBrightnessSlider = state.mediaInfo?.hdrInfo?.isHDR == true,
        hdrOverlayBrightness = session.hdrOverlayBrightness,
        hasExtensions = state.hasExtensions,
        videoAspectMode = session.videoAspectMode,
        activeEngineKind = state.activeEngineKind,
        isTv = state.isTv && useRightDrawer,
        initialPane = state.settingsInitialPane,
    )
    val sheetCallbacks = PlayerSettingsSheetCallbacks(
        onPickSubtitle = callbacks.onPickExternalSubtitle,
        onPickSiblingSubtitle = { viewModel.openSiblingSubtitlePicker(callbacks.onDismissSettingsSheet) },
        onPickSecondarySubtitle = {
            viewModel.openSecondarySiblingSubtitlePicker(
                onOpened = callbacks.onDismissSettingsSheet,
                onFallbackLocalPicker = callbacks.onPickSecondaryLocalSubtitle,
            )
        },
        onClearSecondarySubtitle = viewModel::clearSecondarySubtitle,
        onSelectSubtitle = viewModel::selectSubtitleTrack,
        onSelectAudio = viewModel::selectAudioTrack,
        onSelectSpeed = viewModel::selectSpeed,
        onSelectHwdec = viewModel::selectHwdec,
        onSelectAudioOutput = viewModel::selectAudioOutput,
        onDismiss = callbacks.onDismissSettingsSheet,
        onScaleChange = viewModel::updateSubScale,
        onBorderChange = viewModel::updateSubBorder,
        onBoldChange = viewModel::updateSubBold,
        onSubColorChange = viewModel::updateSubColor,
        onSubPositionChange = viewModel::updateSubPosition,
        onSubBackgroundBoxChange = viewModel::updateSubBackgroundBox,
        onSubStyleOverrideChange = viewModel::updateSubStyleOverride,
        onSecondarySubPositionChange = viewModel::updateSecondarySubPosition,
        onSecondarySubScaleChange = viewModel::updateSecondarySubScale,
        onAdjustSubDelay = viewModel::adjustSubDelay,
        onResetSubDelay = viewModel::resetSubDelay,
        onAdjustAudioDelayMs = viewModel::adjustAudioDelayMs,
        onResetAudioDelayMs = viewModel::resetAudioDelayMs,
        onAudioVolumeBoostChange = viewModel::updateAudioVolumeBoostPercent,
        onNightAudioDrcChange = viewModel::updateNightAudioDrc,
        onHdrOverlayBrightnessChange = viewModel::updateHdrOverlayBrightness,
        onSelectVideoAspectMode = viewModel::selectVideoAspectMode,
        onSwitchSessionEngine = callbacks.onSwitchSessionEngine,
    )
    if (useRightDrawer) {
        AnimatedVisibility(
            visible = state.showSettingsSheet,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            PlayerSettingsSheet(
                state = sheetState,
                callbacks = sheetCallbacks,
                modifier = Modifier.animateEnterExit(
                    enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                    exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                ),
            )
        }
    } else if (state.showSettingsSheet) {
        PlayerSettingsSheet(state = sheetState, callbacks = sheetCallbacks)
    }
}

@Composable
private fun PlayerQueueModalLayer(
    viewModel: PlayerSessionViewModel,
    state: ModalHostState,
    callbacks: ModalHostCallbacks,
    useRightDrawer: Boolean,
) {
    val playbackQueue = state.sessionState.queue ?: return
    val onSelect: (Int) -> Unit = { index ->
        viewModel.setShowEpisodeSheet(false)
        if (index != playbackQueue.currentIndex) viewModel.selectQueueIndex(index)
    }
    val onDismiss: () -> Unit = { viewModel.setShowEpisodeSheet(false) }
    if (useRightDrawer) {
        AnimatedVisibility(
            visible = state.sessionState.showEpisodeSheet,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            PlaybackQueueSheet(
                queue = playbackQueue,
                endBehavior = state.playbackEndBehavior,
                onEndBehaviorChange = callbacks.onPlaybackEndBehaviorChange,
                onSelect = onSelect,
                onDismiss = onDismiss,
                isTv = state.isTv,
                modifier = Modifier.animateEnterExit(
                    enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                    exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                ),
            )
        }
    } else if (state.sessionState.showEpisodeSheet) {
        PlaybackQueueSheet(
            queue = playbackQueue,
            endBehavior = state.playbackEndBehavior,
            onEndBehaviorChange = callbacks.onPlaybackEndBehaviorChange,
            onSelect = onSelect,
            onDismiss = onDismiss,
            isTv = false,
        )
    }
}

@Composable
private fun PlayerMoreActionsModalLayer(
    state: ModalHostState,
    callbacks: ModalHostCallbacks,
    useRightDrawer: Boolean,
) {
    val controlsUiModel = state.controlsUiModel ?: return
    val controlCallbacks = callbacks.controlCallbacks ?: return
    val density = LocalDensity.current
    val containerWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp().value }
    val overflowExt = if (state.isTv) {
        val directCount = computeTvDirectExtensionCapsuleCount(
            containerWidthDp = containerWidthDp,
            hasQueue = controlCallbacks.onOpenEpisodeQueue != null,
        )
        partitionTvExtensionActions(controlsUiModel.visibleExtensionActions, directCount).overflowActions
    } else {
        emptyList()
    }
    if (useRightDrawer) {
        AnimatedVisibility(
            visible = state.showMoreActionsDrawer,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            PlayerMoreActionsDrawer(
                uiModel = controlsUiModel,
                overflowExtensionActions = overflowExt,
                onTriggerExtensionAction = controlCallbacks.onTriggerExtensionAction,
                onSelectAspectMode = controlCallbacks.onSelectVideoAspectMode,
                onSelectSleepTimer = controlCallbacks.onSelectSleepTimer,
                onSeekToChapter = controlCallbacks.onSeekToChapter,
                onCaptureScreenshot = controlCallbacks.onCaptureScreenshot,
                onToggleInfo = controlCallbacks.onToggleInfo,
                onDismiss = callbacks.onDismissMoreActionsDrawer,
                isTv = state.isTv,
                modifier = Modifier.animateEnterExit(
                    enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                    exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                ),
            )
        }
    } else if (state.showMoreActionsDrawer) {
        PlayerMoreActionsDrawer(
            uiModel = controlsUiModel,
            overflowExtensionActions = overflowExt,
            onTriggerExtensionAction = controlCallbacks.onTriggerExtensionAction,
            onSelectAspectMode = controlCallbacks.onSelectVideoAspectMode,
            onSelectSleepTimer = controlCallbacks.onSelectSleepTimer,
            onSeekToChapter = controlCallbacks.onSeekToChapter,
            onCaptureScreenshot = controlCallbacks.onCaptureScreenshot,
            onToggleInfo = controlCallbacks.onToggleInfo,
            onDismiss = callbacks.onDismissMoreActionsDrawer,
            isTv = false,
        )
    }
}

@Composable
internal fun BoxScope.PlayerControlsLayer(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    positionFlow: StateFlow<Long>,
    gestureState: PlayerGestureState,
    rootFocusRequester: FocusRequester,
    onRegisterTvScrubCanceler: (((() -> Boolean)?)) -> Unit = {},
) {
    UvUPlayerOverlayTheme(isTv = uiModel.isTv) {
        if (uiModel.isTv) {
            TvPlayerOverlay(
                uiModel = uiModel,
                callbacks = callbacks,
                positionFlow = positionFlow,
                rootFocusRequester = rootFocusRequester,
                modifier = Modifier.fillMaxSize(),
                onRegisterScrubCanceler = onRegisterTvScrubCanceler,
            )
        } else {
            AnimatedVisibility(
                visible = uiModel.showControls,
                enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
                modifier = Modifier.fillMaxSize(),
            ) {
                PlayerControls(
                    uiModel = uiModel,
                    callbacks = callbacks,
                    positionFlow = positionFlow,
                    interactive = uiModel.showControls,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        PlayerGestureHints(
            gestureState = gestureState,
            longPressSpeed = uiModel.longPressSpeed,
            isPortraitCompanion = uiModel.isPortraitCompanion,
            chapters = uiModel.chapters,
        )
    }
}
