package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.player.shouldKeepScreenOn
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.ui.debug.PerfMonitorOverlay
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUPlayerOverlayTheme
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class PlayerExtensionUiState(
    val portraitCompanionExtIds: List<String>,
    val activePortraitCompanionExtId: String?,
    val anyPortraitCompanion: Boolean,
    val activePortraitCompanionCollapsed: Boolean,
    val anyExtensionModal: Boolean,
    val declarativeExtensionActions: List<ControlBarActionSlotItem>,
)

@Composable
internal fun rememberPlayerExtensionUiState(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    selectedPortraitCompanionExtId: String?,
): PlayerExtensionUiState {
    var portraitCompanionMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasPortraitCompanion.value })
    }
    var portraitCompanionCollapsedMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.isPortraitCompanionCollapsed.value })
    }
    var extensionModalMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasActiveModal.value })
    }
    var extensionActionsMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.controlActions.value })
    }
    LaunchedEffect(controllers) {
        portraitCompanionMap = controllers.mapValues { it.value.hasPortraitCompanion.value }
        portraitCompanionCollapsedMap = controllers.mapValues { it.value.isPortraitCompanionCollapsed.value }
        extensionModalMap = controllers.mapValues { it.value.hasActiveModal.value }
        extensionActionsMap = controllers.mapValues { it.value.controlActions.value }
        controllers.forEach { (extId, ctrl) ->
            launch {
                ctrl.hasPortraitCompanion.collect { enabled ->
                    portraitCompanionMap = portraitCompanionMap + (extId to enabled)
                }
            }
            launch {
                ctrl.isPortraitCompanionCollapsed.collect { collapsed ->
                    portraitCompanionCollapsedMap = portraitCompanionCollapsedMap + (extId to collapsed)
                }
            }
            launch {
                ctrl.hasActiveModal.collect { activeModal ->
                    extensionModalMap = extensionModalMap + (extId to activeModal)
                }
            }
            launch {
                ctrl.controlActions.collect { actions ->
                    extensionActionsMap = extensionActionsMap + (extId to actions)
                }
            }
        }
    }

    val portraitCompanionExtIds = remember(extensions, portraitCompanionMap) {
        extensions.map { it.id }.filter { portraitCompanionMap[it] == true }
    }
    val activePortraitCompanionExtId = remember(selectedPortraitCompanionExtId, portraitCompanionExtIds) {
        resolveSelectedPortraitCompanionExtId(selectedPortraitCompanionExtId, portraitCompanionExtIds)
    }
    val activePortraitCompanionCollapsed = activePortraitCompanionExtId?.let {
        portraitCompanionCollapsedMap[it] == true
    } ?: false
    val declarativeExtensionActions = remember(extensions, extensionActionsMap) {
        extensions.flatMap { ext ->
            extensionActionsMap[ext.id].orEmpty().map { action ->
                ControlBarActionSlotItem(extensionId = ext.id, action = action)
            }
        }
    }
    return PlayerExtensionUiState(
        portraitCompanionExtIds = portraitCompanionExtIds,
        activePortraitCompanionExtId = activePortraitCompanionExtId,
        anyPortraitCompanion = portraitCompanionExtIds.isNotEmpty(),
        activePortraitCompanionCollapsed = activePortraitCompanionCollapsed,
        anyExtensionModal = extensionModalMap.values.any { it },
        declarativeExtensionActions = declarativeExtensionActions,
    )
}

/** 竖屏伴生内容槽（如评论/番剧详情区），展开态占满剩余空间，折叠态贴底包裹 48dp 暗色停靠条。 */
@Composable
internal fun ColumnScope.PlayerPortraitCompanionPane(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    portraitCompanionExtIds: List<String>,
    activeCompanionId: String?,
    onSelectCompanionExtId: (String) -> Unit,
    collapsed: Boolean = false,
) {
    val context = LocalContext.current
    val companionCtrl = activeCompanionId?.let { controllers[it] } ?: return
    if (collapsed) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        ) {
            if (portraitCompanionExtIds.size > 1) {
                val selectedTabIdx = portraitCompanionExtIds.indexOf(activeCompanionId).coerceAtLeast(0)
                SecondaryTabRow(selectedTabIndex = selectedTabIdx) {
                    portraitCompanionExtIds.forEach { extId ->
                        val title = extensions.firstOrNull { it.id == extId }?.resolveShortDisplayName(context) ?: extId
                        Tab(
                            selected = extId == activeCompanionId,
                            onClick = { onSelectCompanionExtId(extId) },
                            text = { Text(title, maxLines = 1) },
                        )
                    }
                }
            }
            Box(modifier = Modifier.fillMaxWidth().wrapContentHeight()) {
                companionCtrl.PortraitCompanionContent(Modifier.fillMaxWidth())
            }
        }
        return
    }
    HorizontalDivider()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        if (portraitCompanionExtIds.size > 1) {
            val selectedTabIdx = portraitCompanionExtIds.indexOf(activeCompanionId).coerceAtLeast(0)
            SecondaryTabRow(selectedTabIndex = selectedTabIdx) {
                portraitCompanionExtIds.forEach { extId ->
                    val title = extensions.firstOrNull { it.id == extId }?.resolveShortDisplayName(context) ?: extId
                    Tab(
                        selected = extId == activeCompanionId,
                        onClick = { onSelectCompanionExtId(extId) },
                        text = { Text(title, maxLines = 1) },
                    )
                }
            }
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            companionCtrl.PortraitCompanionContent(Modifier.fillMaxSize())
        }
    }
}

/** 顶层全屏全局覆盖层（单层暗色主题隔离，竖屏模式下也拥有完整全屏空间，不被 16:9 视频容器裁剪）。 */
@Composable
internal fun BoxScope.PlayerGlobalOverlays(
    sessionState: PlayerSessionUiState,
    state: PlayerState,
    mediaInfo: MediaInfo?,
    engine: PlaybackEngine,
    controllers: Map<String, ExtensionSessionController>,
    effectiveError: String?,
    showInfoPanel: Boolean,
    hasBlockingModalForAutoNext: Boolean = false,
    portraitCompanionCollapsed: Boolean = false,
    systemVolumePct: Int,
    perfMonitorOverlay: Boolean,
    activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    isTv: Boolean,
    onCloseSideDrawer: () -> Unit,
    onCloseInfoPanel: () -> Unit,
    onRetry: () -> Unit,
    onSwitchEngineFromError: ((PlaybackEngineKind) -> Unit)? = null,
    onTriggerAutoNextNow: () -> Unit = {},
    onCancelAutoNext: () -> Unit = {},
    onBack: () -> Unit,
) {
    UvUPlayerOverlayTheme(isTv = isTv) {
        val spacing = UvUDesignTokens.spacing
        // 仅外层做 scrim 淡入淡出，右侧抽屉本体通过 animateEnterExit 独立滑入滑出，避免暗幕在视频中间切出竖缝
        val sideDrawerCtrl = sessionState.activeSideDrawerExtId?.let { controllers[it] }
        AnimatedVisibility(
            visible = sideDrawerCtrl != null,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (sideDrawerCtrl != null) {
                TvExtensionSideDrawerHost(
                    isTv = isTv,
                    onClose = onCloseSideDrawer,
                    modifier = Modifier.fillMaxSize(),
                    drawerPanelModifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                ) {
                    sideDrawerCtrl.SideDrawerContent(
                        isTv = isTv,
                        onClose = onCloseSideDrawer,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = showInfoPanel && mediaInfo != null,
            enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (mediaInfo != null) {
                TechInfoPanel(
                    mediaInfo = mediaInfo,
                    state = state,
                    systemVolumePct = systemVolumePct,
                    engine = engine,
                    onClose = onCloseInfoPanel,
                    isTv = isTv,
                    modifier = Modifier.fillMaxSize(),
                    drawerPanelModifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                )
            }
        }

        sessionState.toastMessage?.let { msg ->
            GestureHint(
                text = msg,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top),
                    )
                    .padding(top = spacing.md)
                    .widthIn(max = 380.dp),
            )
        }

        if (perfMonitorOverlay) {
            PerfMonitorOverlay(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Start),
                    )
                    .padding(top = spacing.sm, start = spacing.sm),
            )
        }

        val autoNextSec = sessionState.autoNextCountdownSec
        if (autoNextSec != null &&
            effectiveError == null &&
            !showInfoPanel &&
            !hasBlockingModalForAutoNext &&
            sessionState.activeSideDrawerExtId == null
        ) {
            val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val collapsedDockClearance = if (!isTv && !isLandscape && portraitCompanionCollapsed) 56.dp else 0.dp
            AutoNextCountdownPill(
                secondsLeft = autoNextSec,
                nextTitle = sessionState.autoNextTargetTitle.orEmpty(),
                isTv = isTv,
                onPlayNow = onTriggerAutoNextNow,
                onCancel = onCancelAutoNext,
                modifier = Modifier
                    .align(if (isTv || isLandscape) Alignment.BottomEnd else Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                    )
                    .padding(
                        start = if (isTv) spacing.tvOverscanHorizontal else spacing.lg,
                        end = if (isTv) spacing.tvOverscanHorizontal else spacing.lg,
                        top = if (isTv) spacing.tvOverscanVertical else spacing.lg,
                        bottom = (if (isTv) spacing.tvOverscanVertical else spacing.lg) + collapsedDockClearance,
                    ),
            )
        }

        effectiveError?.let { err ->
            val targetEngine = if (activeEngineKind == PlaybackEngineKind.MEDIA3) {
                PlaybackEngineKind.MPV
            } else {
                PlaybackEngineKind.MEDIA3
            }
            val alternateLabel = stringResource(
                if (targetEngine == PlaybackEngineKind.MPV) {
                    R.string.player_engine_mpv_label
                } else {
                    R.string.player_engine_media3_label
                },
            )
            PlaybackErrorOverlay(
                error = err,
                onRetry = onRetry,
                onBack = onBack,
                alternateEngineLabel = if (onSwitchEngineFromError != null) alternateLabel else null,
                onSwitchEngine = onSwitchEngineFromError?.let { switchFn -> { switchFn(targetEngine) } },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** 播放器模态层托管：设置抽屉、选集列表、同目录字幕选择器与全部扩展弹窗。 */
@Composable
internal fun PlayerModalHost(
    viewModel: PlayerSessionViewModel,
    sessionState: PlayerSessionUiState,
    state: PlayerState,
    tracks: TrackList,
    playTitle: String,
    speedPresets: List<Float>,
    playbackEndBehavior: PlaybackEndBehavior,
    onPlaybackEndBehaviorChange: (PlaybackEndBehavior) -> Unit,
    showSettingsSheet: Boolean,
    settingsInitialPane: PlayerSettingsPane = PlayerSettingsPane.SUBTITLE,
    onDismissSettingsSheet: () -> Unit,
    showMoreActionsDrawer: Boolean = false,
    onDismissMoreActionsDrawer: () -> Unit = {},
    controlsUiModel: PlayerControlsUiModel? = null,
    controlCallbacks: PlayerControlCallbacks? = null,
    onPickExternalSubtitle: (() -> Unit)?,
    onPickSecondaryLocalSubtitle: (() -> Unit)? = null,
    mediaInfo: MediaInfo? = null,
    hasExtensions: Boolean = false,
    onSwitchSessionEngine: ((PlaybackEngineKind) -> Unit)? = null,
    activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    isTv: Boolean,
) {
    UvUPlayerOverlayTheme(isTv = isTv) {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useRightDrawer = isTv || isLandscape
        val showHdrBrightnessSlider = mediaInfo?.hdrInfo?.isHDR == true

        if (useRightDrawer) {
            AnimatedVisibility(
                visible = showSettingsSheet,
                enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
                modifier = Modifier.fillMaxSize(),
            ) {
                PlayerSettingsSheet(
                    tracks = tracks,
                    currentSpeed = state.rate,
                    speedPresets = speedPresets,
                    hwdec = sessionState.currentHwdec,
                    audioOutput = sessionState.currentAudioOutput,
                    onPickSubtitle = onPickExternalSubtitle,
                    onPickSiblingSubtitle = {
                        viewModel.openSiblingSubtitlePicker(onDismissSettingsSheet)
                    },
                    onPickSecondarySubtitle = {
                        viewModel.openSecondarySiblingSubtitlePicker(
                            onOpened = onDismissSettingsSheet,
                            onFallbackLocalPicker = onPickSecondaryLocalSubtitle,
                        )
                    },
                    onClearSecondarySubtitle = viewModel::clearSecondarySubtitle,
                    secondarySubName = sessionState.secondarySubName,
                    secondarySubPosition = sessionState.secondarySubPosition,
                    onSecondarySubPositionChange = viewModel::updateSecondarySubPosition,
                    secondarySubScale = sessionState.secondarySubScale,
                    onSecondarySubScaleChange = viewModel::updateSecondarySubScale,
                    onSelectSubtitle = viewModel::selectSubtitleTrack,
                    onSelectAudio = viewModel::selectAudioTrack,
                    onSelectSpeed = viewModel::selectSpeed,
                    onSelectHwdec = viewModel::selectHwdec,
                    onSelectAudioOutput = viewModel::selectAudioOutput,
                    onDismiss = onDismissSettingsSheet,
                    scale = sessionState.subScale,
                    subColor = sessionState.subColor,
                    borderSize = sessionState.subBorder,
                    bold = sessionState.subBold,
                    subPosition = sessionState.subPosition,
                    subBackgroundBox = sessionState.subBackgroundBox,
                    subStyleOverride = sessionState.subStyleOverride,
                    onScaleChange = viewModel::updateSubScale,
                    onSubColorChange = viewModel::updateSubColor,
                    onBorderChange = viewModel::updateSubBorder,
                    onBoldChange = viewModel::updateSubBold,
                    onSubPositionChange = viewModel::updateSubPosition,
                    onSubBackgroundBoxChange = viewModel::updateSubBackgroundBox,
                    onSubStyleOverrideChange = viewModel::updateSubStyleOverride,
                    subDelaySec = sessionState.subDelaySec,
                    onAdjustSubDelay = viewModel::adjustSubDelay,
                    onResetSubDelay = viewModel::resetSubDelay,
                    audioDelayMs = sessionState.audioDelayMs,
                    onAdjustAudioDelayMs = viewModel::adjustAudioDelayMs,
                    onResetAudioDelayMs = viewModel::resetAudioDelayMs,
                    audioVolumeBoostPercent = sessionState.audioVolumeBoostPercent,
                    onAudioVolumeBoostChange = viewModel::updateAudioVolumeBoostPercent,
                    nightAudioDrc = sessionState.nightAudioDrc,
                    onNightAudioDrcChange = viewModel::updateNightAudioDrc,
                    audioPassthroughActive = mediaInfo?.audioPassthroughActive == true,
                    showHdrBrightnessSlider = showHdrBrightnessSlider,
                    hdrOverlayBrightness = sessionState.hdrOverlayBrightness,
                    onHdrOverlayBrightnessChange = viewModel::updateHdrOverlayBrightness,
                    hasExtensions = hasExtensions,
                    videoAspectMode = sessionState.videoAspectMode,
                    onSelectVideoAspectMode = viewModel::selectVideoAspectMode,
                    onSwitchSessionEngine = onSwitchSessionEngine,
                    activeEngineKind = activeEngineKind,
                    isTv = isTv,
                    initialPane = settingsInitialPane,
                    modifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                        exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                    ),
                )
            }
        } else if (showSettingsSheet) {
            // 竖屏手机使用原生 ModalBottomSheet 纵向动效，不套外层水平 AnimatedVisibility 防 160ms 退场滞留
            PlayerSettingsSheet(
                tracks = tracks,
                currentSpeed = state.rate,
                speedPresets = speedPresets,
                hwdec = sessionState.currentHwdec,
                audioOutput = sessionState.currentAudioOutput,
                onPickSubtitle = onPickExternalSubtitle,
                onPickSiblingSubtitle = {
                    viewModel.openSiblingSubtitlePicker(onDismissSettingsSheet)
                },
                onPickSecondarySubtitle = {
                    viewModel.openSecondarySiblingSubtitlePicker(
                        onOpened = onDismissSettingsSheet,
                        onFallbackLocalPicker = onPickSecondaryLocalSubtitle,
                    )
                },
                onClearSecondarySubtitle = viewModel::clearSecondarySubtitle,
                secondarySubName = sessionState.secondarySubName,
                secondarySubPosition = sessionState.secondarySubPosition,
                onSecondarySubPositionChange = viewModel::updateSecondarySubPosition,
                secondarySubScale = sessionState.secondarySubScale,
                onSecondarySubScaleChange = viewModel::updateSecondarySubScale,
                onSelectSubtitle = viewModel::selectSubtitleTrack,
                onSelectAudio = viewModel::selectAudioTrack,
                onSelectSpeed = viewModel::selectSpeed,
                onSelectHwdec = viewModel::selectHwdec,
                onSelectAudioOutput = viewModel::selectAudioOutput,
                onDismiss = onDismissSettingsSheet,
                scale = sessionState.subScale,
                subColor = sessionState.subColor,
                borderSize = sessionState.subBorder,
                bold = sessionState.subBold,
                subPosition = sessionState.subPosition,
                subBackgroundBox = sessionState.subBackgroundBox,
                subStyleOverride = sessionState.subStyleOverride,
                onScaleChange = viewModel::updateSubScale,
                onSubColorChange = viewModel::updateSubColor,
                onBorderChange = viewModel::updateSubBorder,
                onBoldChange = viewModel::updateSubBold,
                onSubPositionChange = viewModel::updateSubPosition,
                onSubBackgroundBoxChange = viewModel::updateSubBackgroundBox,
                onSubStyleOverrideChange = viewModel::updateSubStyleOverride,
                subDelaySec = sessionState.subDelaySec,
                onAdjustSubDelay = viewModel::adjustSubDelay,
                onResetSubDelay = viewModel::resetSubDelay,
                audioDelayMs = sessionState.audioDelayMs,
                onAdjustAudioDelayMs = viewModel::adjustAudioDelayMs,
                onResetAudioDelayMs = viewModel::resetAudioDelayMs,
                audioVolumeBoostPercent = sessionState.audioVolumeBoostPercent,
                onAudioVolumeBoostChange = viewModel::updateAudioVolumeBoostPercent,
                nightAudioDrc = sessionState.nightAudioDrc,
                onNightAudioDrcChange = viewModel::updateNightAudioDrc,
                audioPassthroughActive = mediaInfo?.audioPassthroughActive == true,
                showHdrBrightnessSlider = showHdrBrightnessSlider,
                hdrOverlayBrightness = sessionState.hdrOverlayBrightness,
                onHdrOverlayBrightnessChange = viewModel::updateHdrOverlayBrightness,
                hasExtensions = hasExtensions,
                videoAspectMode = sessionState.videoAspectMode,
                onSelectVideoAspectMode = viewModel::selectVideoAspectMode,
                onSwitchSessionEngine = onSwitchSessionEngine,
                activeEngineKind = activeEngineKind,
                isTv = false,
                initialPane = settingsInitialPane,
            )
        }

        val playbackQueue = sessionState.queue
        if (useRightDrawer) {
            AnimatedVisibility(
                visible = sessionState.showEpisodeSheet && playbackQueue != null,
                enter = fadeIn(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (playbackQueue != null) {
                    PlaybackQueueSheet(
                        queue = playbackQueue,
                        endBehavior = playbackEndBehavior,
                        onEndBehaviorChange = onPlaybackEndBehaviorChange,
                        onSelect = { index ->
                            viewModel.setShowEpisodeSheet(false)
                            if (index != playbackQueue.currentIndex) viewModel.selectQueueIndex(index)
                        },
                        onDismiss = { viewModel.setShowEpisodeSheet(false) },
                        isTv = isTv,
                        modifier = Modifier.animateEnterExit(
                            enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                            exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                        ),
                    )
                }
            }
        } else if (sessionState.showEpisodeSheet && playbackQueue != null) {
            PlaybackQueueSheet(
                queue = playbackQueue,
                endBehavior = playbackEndBehavior,
                onEndBehaviorChange = onPlaybackEndBehaviorChange,
                onSelect = { index ->
                    viewModel.setShowEpisodeSheet(false)
                    if (index != playbackQueue.currentIndex) viewModel.selectQueueIndex(index)
                },
                onDismiss = { viewModel.setShowEpisodeSheet(false) },
                isTv = false,
            )
        }

        if (controlsUiModel != null && controlCallbacks != null) {
            val density = LocalDensity.current
            val containerWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp().value }
            val overflowExt = if (isTv) {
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
                    visible = showMoreActionsDrawer,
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
                        onDismiss = onDismissMoreActionsDrawer,
                        isTv = isTv,
                        modifier = Modifier.animateEnterExit(
                            enter = slideInHorizontally(tween(UvUMotion.DRAWER_ENTER_MS, easing = FastOutSlowInEasing)) { it },
                            exit = slideOutHorizontally(tween(UvUMotion.DRAWER_EXIT_MS, easing = FastOutSlowInEasing)) { it },
                        ),
                    )
                }
            } else if (showMoreActionsDrawer) {
                // 竖屏手机走原生 ModalBottomSheet 纵向动效，跳过外层横向滑入 AnimatedVisibility
                PlayerMoreActionsDrawer(
                    uiModel = controlsUiModel,
                    overflowExtensionActions = overflowExt,
                    onTriggerExtensionAction = controlCallbacks.onTriggerExtensionAction,
                    onSelectAspectMode = controlCallbacks.onSelectVideoAspectMode,
                    onSelectSleepTimer = controlCallbacks.onSelectSleepTimer,
                    onSeekToChapter = controlCallbacks.onSeekToChapter,
                    onCaptureScreenshot = controlCallbacks.onCaptureScreenshot,
                    onToggleInfo = controlCallbacks.onToggleInfo,
                    onDismiss = onDismissMoreActionsDrawer,
                    isTv = false,
                )
            }
        }

        if (sessionState.showSiblingSubDialog) {
            val forSecondary = sessionState.siblingSubDialogForSecondary
            SiblingSubtitleDialog(
                candidates = sessionState.siblingSubs,
                playTitle = playTitle,
                title = stringResource(
                    if (forSecondary) R.string.player_sibling_sub_secondary_title else R.string.player_sibling_sub_title,
                ),
                emptyMessage = stringResource(
                    if (forSecondary) R.string.player_sibling_sub_secondary_empty else R.string.player_sibling_sub_empty,
                ),
                onPickLocalFile = if (forSecondary) onPickSecondaryLocalSubtitle else onPickExternalSubtitle,
                onSelect = viewModel::selectSiblingSubtitle,
                onDismiss = { viewModel.setShowSiblingSubDialog(false) },
            )
        }

        sessionState.controllers.values.forEach { ctrl ->
            ctrl.OverlayDialogsContent()
        }
    }
}

@Stable
internal class PortraitOrientationController(
    private val activity: Activity?,
    private val isInPipModeProvider: () -> Boolean = { false },
) {
    var fullscreenRequested by mutableStateOf(false)
        private set
    var awaitingPortraitRelease by mutableStateOf(false)
        private set

    fun enterFullscreen() {
        fullscreenRequested = true
        awaitingPortraitRelease = false
        if (!isInPipModeProvider()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    fun exitFullscreen() {
        fullscreenRequested = false
        awaitingPortraitRelease = true
        if (!isInPipModeProvider()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    fun releaseOrientationLock() {
        awaitingPortraitRelease = false
        if (!isInPipModeProvider()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

@Composable
internal fun rememberPortraitOrientationController(
    activity: Activity?,
    orientation: Int,
    isInPipMode: Boolean = false,
): PortraitOrientationController {
    val latestPipMode = androidx.compose.runtime.rememberUpdatedState(isInPipMode)
    val controller = remember(activity) { PortraitOrientationController(activity) { latestPipMode.value } }
    LaunchedEffect(orientation, controller.awaitingPortraitRelease, isInPipMode) {
        if (!isInPipMode && controller.awaitingPortraitRelease && orientation == Configuration.ORIENTATION_PORTRAIT) {
            delay(350)
            controller.releaseOrientationLock()
        }
    }
    DisposableEffect(activity) {
        onDispose { controller.releaseOrientationLock() }
    }
    return controller
}

@Composable
internal fun PlayerWindowSideEffects(
    activity: Activity?,
    lifecycleOwner: LifecycleOwner,
    viewModel: PlayerSessionViewModel,
    state: PlayerState,
    mediaInfo: MediaInfo?,
    isTv: Boolean = false,
    tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    videoSurfaceView: SurfaceView? = null,
) {
    DisposableEffect(state.paused, state.status) {
        activity?.window?.let { window ->
            if (state.shouldKeepScreenOn()) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        onDispose {}
    }

    // TV 端 TvRefreshRateMode.ALWAYS（强制匹配）：按当前物理分辨率选择与视频帧率精确匹配的 Display.Mode（1x 优先，其次 2x/3x 倍频）。
    // 使用 LaunchedEffect 响应模式/帧率更新，切集瞬间 videoFps == 0.0 时保持当前刷新率，避免 24Hz→60Hz→24Hz 双次 HDMI 黑屏；
    // 独立的 DisposableEffect(activity, isTv) 仅在退出播放页时复位 preferredDisplayModeId = 0。
    val videoFps = mediaInfo?.fps ?: 0.0
    LaunchedEffect(activity, isTv, tvRefreshRateMode, videoFps) {
        if (!isTv || activity == null) return@LaunchedEffect
        runCatching {
            val window = activity.window
            val lp = window.attributes
            if (tvRefreshRateMode != TvRefreshRateMode.ALWAYS) {
                if (lp.preferredDisplayModeId != 0) {
                    lp.preferredDisplayModeId = 0
                    window.attributes = lp
                }
                return@runCatching
            }
            if (videoFps <= 10.0) return@runCatching
            @Suppress("DEPRECATION")
            val display = if (android.os.Build.VERSION.SDK_INT >= 30) activity.display else activity.windowManager.defaultDisplay
            val currentMode = display?.mode
            val supported = display?.supportedModes ?: emptyArray()
            val targetMode = if (currentMode != null) {
                selectBestDisplayModeForFps(
                    videoFps = videoFps,
                    currentWidth = currentMode.physicalWidth,
                    currentHeight = currentMode.physicalHeight,
                    modes = supported.map { it.modeId to Triple(it.physicalWidth, it.physicalHeight, it.refreshRate) },
                )
            } else {
                null
            }
            if (targetMode != null && lp.preferredDisplayModeId != targetMode) {
                lp.preferredDisplayModeId = targetMode
                window.attributes = lp
            }
        }
    }
    // TV 端 MPV 兼容核无黑屏刷新率匹配（API 31+ `CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`，API 30 使用 2 参 `setFrameRate`）
    LaunchedEffect(isTv, activeEngineKind, tvRefreshRateMode, videoFps, videoSurfaceView) {
        if (!isTv || activeEngineKind != PlaybackEngineKind.MPV || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@LaunchedEffect
        }
        val surface = videoSurfaceView?.holder?.surface?.takeIf { it.isValid } ?: return@LaunchedEffect
        runCatching {
            if (tvRefreshRateMode == TvRefreshRateMode.SEAMLESS_ONLY && videoFps > 10.0) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    surface.setFrameRate(
                        videoFps.toFloat(),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                    )
                } else {
                    surface.setFrameRate(
                        videoFps.toFloat(),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    )
                }
            } else {
                // 从 SEAMLESS_ONLY 切到 OFF 或 ALWAYS 时复位 Surface 帧率提示，避免旧帧率锁定残留
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    surface.setFrameRate(
                        0f,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                    )
                } else {
                    surface.setFrameRate(
                        0f,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    )
                }
            }
        }
    }

    DisposableEffect(activity, isTv) {
        onDispose {
            if (isTv && activity != null) {
                runCatching {
                    val lp = activity.window.attributes
                    if (lp.preferredDisplayModeId != 0) {
                        lp.preferredDisplayModeId = 0
                        activity.window.attributes = lp
                    }
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> viewModel.onLifecycleStop()
                Lifecycle.Event.ON_START -> viewModel.onLifecycleStart()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** 纯函数：在保持当前物理分辨率不变的前提下，为目标视频帧率挑选最佳 Display.Mode（1x 精确匹配优先，其次 2x/3x 倍频）。 */
internal fun selectBestDisplayModeForFps(
    videoFps: Double,
    currentWidth: Int,
    currentHeight: Int,
    modes: List<Pair<Int, Triple<Int, Int, Float>>>,
): Int? {
    if (videoFps <= 10.0) return null
    val sameRes = modes.filter { (_, spec) -> spec.first == currentWidth && spec.second == currentHeight }
    if (sameRes.isEmpty()) return null
    for (multiplier in intArrayOf(1, 2, 3)) {
        val desiredHz = videoFps * multiplier
        val best = sameRes
            .map { (id, spec) -> id to kotlin.math.abs(spec.third.toDouble() - desiredHz) }
            .filter { (_, diff) -> diff <= 0.15 }
            .minByOrNull { (_, diff) -> diff }
        if (best != null) return best.first
    }
    return null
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
            // TV HUD 常驻组合（不在外层包 AnimatedVisibility），视觉层在 TvPlayerOverlay 内部淡入淡出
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

internal fun executeTopOverlayClose(
    overlayState: PlayerOverlayState,
    controllers: Map<String, ExtensionSessionController>,
    onCloseSideDrawer: () -> Unit,
    onCloseInfoPanel: () -> Unit,
    onCloseSettings: () -> Unit,
    onCloseEpisodeQueue: () -> Unit,
    onCloseSiblingSubs: () -> Unit,
    onCloseMoreActions: () -> Unit = {},
    onCloseAutoNextCountdown: () -> Unit = {},
    onClosePlaybackError: () -> Unit,
): Boolean = when (resolveTopOverlayCloseAction(overlayState)) {
    TopOverlayCloseAction.CLOSE_EXTENSION_MODAL -> controllers.values.any {
        runCatching { it.requestCloseModal() }.getOrDefault(false)
    }
    TopOverlayCloseAction.CLOSE_SIDE_DRAWER -> {
        onCloseSideDrawer()
        true
    }
    TopOverlayCloseAction.CLOSE_INFO_PANEL -> {
        onCloseInfoPanel()
        true
    }
    TopOverlayCloseAction.CLOSE_SETTINGS -> {
        onCloseSettings()
        true
    }
    TopOverlayCloseAction.CLOSE_EPISODE_QUEUE -> {
        onCloseEpisodeQueue()
        true
    }
    TopOverlayCloseAction.CLOSE_SIBLING_SUBS -> {
        onCloseSiblingSubs()
        true
    }
    TopOverlayCloseAction.CLOSE_MORE_ACTIONS -> {
        onCloseMoreActions()
        true
    }
    TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN -> {
        onCloseAutoNextCountdown()
        true
    }
    TopOverlayCloseAction.CLOSE_PLAYBACK_ERROR -> {
        onClosePlaybackError()
        true
    }
    TopOverlayCloseAction.NONE -> false
}

internal fun dispatchPlayerHardwareKeyDown(
    keyEvent: KeyEvent,
    viewModel: PlayerSessionViewModel,
    sessionState: PlayerSessionUiState,
    state: PlayerState,
    showControls: Boolean,
    overlayState: PlayerOverlayState,
    hasPendingBlindSeek: Boolean = false,
    onStepBlindSeek: ((Long) -> Unit)? = null,
    onCancelBlindSeek: () -> Boolean = { false },
    onStopAndExit: () -> Unit = {},
    onSetShowControls: (Boolean) -> Unit,
    onSetShowInfoPanel: (Boolean) -> Unit,
    onCloseTopOverlay: () -> Boolean,
    onCancelActiveScrub: () -> Boolean = { false },
    onRenewControlsDeadline: (Boolean) -> Unit,
): Boolean {
    if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
    val action = resolveTvRemoteKeyDown(
        keyCode = keyEvent.keyCode,
        repeatCount = keyEvent.repeatCount,
        hudVisible = showControls,
        hasModalOrDrawer = overlayState.hasAnyModal,
        infoPanelOnlyOpen = overlayState.infoPanelOnlyOpen,
        hasPendingBlindSeek = hasPendingBlindSeek,
    )
    return when (action.command) {
        TvRemoteKeyCommand.PLAY_PAUSE -> {
            if (state.paused) viewModel.requestPlay() else viewModel.requestPause()
            onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.PLAY -> {
            viewModel.requestPlay()
            onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.PAUSE -> {
            viewModel.requestPause()
            onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.STOP_AND_EXIT -> {
            onCancelBlindSeek()
            viewModel.prepareForExit()
            onStopAndExit()
            true
        }
        TvRemoteKeyCommand.SEEK_DELTA -> {
            if (onStepBlindSeek != null) {
                onStepBlindSeek(action.seekDeltaMs)
            } else {
                val base = viewModel.engine.position.value
                val target = (base + action.seekDeltaMs).coerceIn(0L, state.durationMs.coerceAtLeast(0L))
                viewModel.performSeekTo(target)
                viewModel.showSeekToast(target)
            }
            onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.PREVIOUS_EPISODE -> {
            onCancelBlindSeek()
            viewModel.selectPreviousEpisode()
            onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.NEXT_EPISODE -> {
            onCancelBlindSeek()
            viewModel.selectNextEpisode()
            onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.CONSUME -> true
        TvRemoteKeyCommand.TOGGLE_HUD -> {
            val next = !showControls
            onSetShowControls(next)
            if (next) onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.SHOW_HUD -> {
            onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.TOGGLE_INFO -> {
            val nextInfo = !overlayState.showInfoPanel
            if (nextInfo) viewModel.cancelAutoNextCountdown()
            onSetShowInfoPanel(nextInfo)
            true
        }
        TvRemoteKeyCommand.CLOSE_TOP_OVERLAY -> {
            when {
                onCancelBlindSeek() -> Unit
                onCloseTopOverlay() -> Unit
                onCancelActiveScrub() -> Unit
                showControls -> onSetShowControls(false)
            }
            true
        }
        TvRemoteKeyCommand.FORWARD_TO_EXTENSION -> {
            sessionState.controllers.values.any { ctrl ->
                runCatching { ctrl.onKeyEvent(keyEvent.keyCode) }.getOrDefault(false)
            }
        }
        TvRemoteKeyCommand.NONE -> {
            if (showControls && !overlayState.hasAnyModal) {
                onRenewControlsDeadline(false)
            }
            false
        }
    }
}
