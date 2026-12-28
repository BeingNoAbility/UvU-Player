package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Rect
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens

private data class PlayerStageState(
    val activeEngineKind: PlaybackEngineKind,
    val engineGeneration: Long,
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val chapters: List<ChapterInfo>,
    val media3SubEngine: SubtitleEngine?,
    val subContentVersion: Long,
    val presentation: PlayerPresentation,
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val isPortraitOrientation: Boolean,
    val longPressSpeed: Float,
    val effectiveShowInfoPanel: Boolean,
    val playbackEndBehavior: PlaybackEndBehavior,
    val hasAnyModal: Boolean,
    val layoutSettled: Boolean = true,
)

private data class PlayerOverlayHostBundle(
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val tracks: TrackList,
    val playTitle: String,
    val effectiveError: String?,
    val effectiveShowInfoPanel: Boolean,
    val overlayState: PlayerOverlayState,
    val activeEngineKind: PlaybackEngineKind,
    val playbackEndBehavior: PlaybackEndBehavior,
    val onPlaybackEndBehaviorChange: (PlaybackEndBehavior) -> Unit,
    val controlsUiModel: PlayerControlsUiModel,
    val controlCallbacks: PlayerControlCallbacks,
    val filePickers: PlayerFilePickerActions,
    val portraitCompanionCollapsed: Boolean,
    val curtainVisible: Boolean,
    val curtainCompactTopBar: Boolean,
    val perfMonitorOverlay: Boolean,
    val hasExtensions: Boolean,
    val isTv: Boolean,
)

/**
 * 纯净统一播放器编排层（手机 + Android TV）：
 * - 引擎/切集/跨源 FD/进度落盘/扩展会话由 [PlayerSessionViewModel] 托管；
 * - 手势与提示由 [PlayerGestureLayer] 托管，控制栏、全局覆盖层与模态弹窗由 [PlayerModalHost] 托管；
 * - 覆盖层叠放与返回仲裁统一由 [PlayerOverlayState] 与 [resolveTopOverlayCloseAction] 单源驱动。
 */
@Composable
fun PlayerScreen(
    viewModel: PlayerSessionViewModel,
    playbackEndBehavior: PlaybackEndBehavior = PlaybackEndBehavior.AUTO_NEXT,
    onPlaybackEndBehaviorChange: (PlaybackEndBehavior) -> Unit = {},
    autoLandscapeForWideVideo: Boolean = true,
    longPressSpeed: Float = 2f,
    perfMonitorOverlay: Boolean = false,
    isInPipMode: Boolean = false,
    onVideoBoundsChanged: ((Rect) -> Unit)? = null,
    onRegisterKeyEventHandler: (((KeyEvent) -> Boolean) -> Unit)? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val isTv = rememberIsTvDevice()
    val configuration = LocalConfiguration.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val activeEngineKind by viewModel.activeEngineKind.collectAsStateWithLifecycle()
    val engineGeneration by viewModel.engineGeneration.collectAsStateWithLifecycle()
    val sessionState by viewModel.uiState.collectAsStateWithLifecycle()
    val state by viewModel.engineState.collectAsStateWithLifecycle()
    val mediaInfo by viewModel.mediaInfo.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val extensions by PlayerExtensionHost.extensions.collectAsStateWithLifecycle()
    val extensionsInitialized by PlayerExtensionHost.initialized.collectAsStateWithLifecycle()
    val extensionsReady = extensions.isEmpty() || extensionsInitialized
    val media3SubEngine by viewModel.engine.activeMedia3SubtitleEngine.collectAsStateWithLifecycle()
    val subContentVersion = media3SubEngine?.contentVersion?.collectAsStateWithLifecycle()?.value ?: 0L

    val ui = remember { PlayerScreenUiHolders() }
    var userManuallyToggledOrientation by remember(sessionState.episodeGeneration) { mutableStateOf(false) }
    val gestureState = rememberPlayerGestureState()
    val filePickers = rememberPlayerExternalFilePickers(viewModel)
    val orientationController = rememberPortraitOrientationController(activity, configuration.orientation, isInPipMode)
    val extUi = rememberPlayerExtensionUiState(
        extensions, sessionState.controllers, sessionState.selectedPortraitCompanionExtId,
        isTv, extensionsReady, sessionState.preservedPortraitCollapsedByExtId,
    )

    PlayerWindowSideEffects(
        activity, lifecycleOwner, viewModel, state, mediaInfo,
        isTv, sessionState.tvRefreshRateMode, activeEngineKind, ui.videoSurfaceView,
    )

    val isPortraitOrientation = configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    val isVerticalVideo = mediaInfo?.isVerticalVideo == true
    val effectiveError = sessionState.credentialError ?: state.error
    val rawPresentation = resolvePlayerPresentation(
        extUi.anyPortraitCompanion, orientationController.fullscreenRequested,
        isPortraitOrientation, isTv, isInPipMode, isVerticalVideo,
    )
    val settlement = rememberPlayerPortraitSettlement(
        PortraitPresentationSettlementParams(
            viewModel, ui, sessionState, state, mediaInfo, tracks, extUi,
            isTv, isInPipMode, isPortraitOrientation, orientationController.fullscreenRequested,
            autoLandscapeForWideVideo, userManuallyToggledOrientation, extensionsReady, effectiveError,
        ),
    )
    val presentation = if (settlement.layoutSettled) rawPresentation else PlayerPresentation.FULLSCREEN
    val isPortraitCompanion = presentation == PlayerPresentation.PORTRAIT_COMPANION
    val activeCompanionCollapsed = isPortraitCompanion && extUi.activePortraitCompanionCollapsed
    val effectiveShowInfoPanel = ui.showInfoPanel && mediaInfo != null
    val overlayState = buildPlayerOverlayState(sessionState, ui, effectiveShowInfoPanel, extUi.anyExtensionModal, effectiveError)
    val policy = PlayerScreenPolicyParams(
        isTv, isInPipMode, isPortraitOrientation, isPortraitCompanion,
        orientationController.fullscreenRequested, autoLandscapeForWideVideo, effectiveError,
        extensionsReady, settlement.curtainVisible,
    )

    PlayerAutoLandscapeAndControlEffects(
        viewModel, ui, sessionState, mediaInfo, extUi, gestureState,
        overlayState, orientationController, userManuallyToggledOrientation, policy,
    )
    val backAndKey = rememberPlayerBackAndKeyBinding(
        viewModel, ui, sessionState, state, mediaInfo, extUi, overlayState,
        orientationController, policy, { userManuallyToggledOrientation = true }, onRegisterKeyEventHandler, onBack,
    )
    PlayerThumbnailCaptureEffects(viewModel, sessionState, state, mediaInfo, tracks, ui.videoSurfaceView)

    val visibleExtActions = remember(extUi.declarativeExtensionActions, presentation, extUi.portraitCompanionExtIds) {
        filterControlBarActionsForPresentation(extUi.declarativeExtensionActions, presentation, extUi.portraitCompanionExtIds.toSet())
    }
    val controlsUiModel = buildPlayerControlsUiModel(
        PlayerControlsUiModelInput(
            sessionState, state, mediaInfo, chapters, ui, overlayState, visibleExtActions,
            extUi.timelineDensityCurve, isTv, isPortraitCompanion, orientationController.fullscreenRequested,
            longPressSpeed, filePickers.onAuthorizeExternalLocalFolder != null,
        ),
    )
    val controlCallbacks = buildPlayerControlCallbacks(
        PlayerControlCallbacksContext(
            context, scope, viewModel, ui, orientationController, state, mediaInfo, effectiveShowInfoPanel,
            controlsUiModel.hasEpisodeQueue, sessionState.queue != null, isTv, isInPipMode, isVerticalVideo,
            isPortraitOrientation, backAndKey.handleBack, backAndKey.closeAllOtherDrawers,
            filePickers.onAuthorizeExternalLocalFolder ?: {},
        ) { userManuallyToggledOrientation = true },
    )

    val rootFocusRequester = ui.rootFocusRequester
    val scaleTransform = if (ui.backProgress > 0f && !isInPipMode) {
        val factor = 1f - ui.backProgress * 0.1f
        Modifier.graphicsLayer { scaleX = factor; scaleY = factor }
    } else Modifier
    val fallbackKeyMod = if (onRegisterKeyEventHandler == null) {
        Modifier.onPreviewKeyEvent { backAndKey.handleHardwareKeyDown(it.nativeKeyEvent) }
    } else Modifier

    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black).then(scaleTransform)
            .focusRequester(rootFocusRequester)
            .focusProperties { canFocus = !overlayState.hasAnyModal && (!isTv || !ui.showControls) }
            .focusable().then(fallbackKeyMod),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 始终保持 PlayerVideoStage 位于 Column 槽位 0，保护 SurfaceView 硬件打洞不重建
            val stageModifier = Modifier.videoStageLayout(
                this, isInPipMode, isPortraitCompanion, activeCompanionCollapsed, isTv, onVideoBoundsChanged,
            )
            PlayerVideoStage(
                viewModel, activity, ui, gestureState,
                PlayerStageState(
                    activeEngineKind, engineGeneration, sessionState, state, mediaInfo, chapters,
                    media3SubEngine, subContentVersion, presentation, isTv, isInPipMode,
                    isPortraitOrientation, longPressSpeed, effectiveShowInfoPanel,
                    playbackEndBehavior, overlayState.hasAnyModal, settlement.layoutSettled,
                ),
                controlsUiModel, controlCallbacks, rootFocusRequester, stageModifier,
            )
            if (isPortraitCompanion && !isInPipMode) {
                PlayerPortraitLayout(
                    extensions, sessionState.controllers, extUi, activeCompanionCollapsed,
                    viewModel::setSelectedPortraitCompanionExtId,
                )
            }
        }
        if (!isInPipMode) {
            PlayerLandscapeAndTvLayout(
                viewModel, ui, gestureState,
                PlayerOverlayHostBundle(
                    sessionState, state, mediaInfo, tracks,
                    sessionState.prepared?.playTitle ?: sessionState.currentRequest?.title.orEmpty(),
                    effectiveError, effectiveShowInfoPanel, overlayState, activeEngineKind,
                    playbackEndBehavior, onPlaybackEndBehaviorChange, controlsUiModel, controlCallbacks,
                    filePickers, isPortraitCompanion && activeCompanionCollapsed, settlement.curtainVisible,
                    rawPresentation == PlayerPresentation.PORTRAIT_COMPANION, perfMonitorOverlay, extensions.isNotEmpty(), isTv,
                ),
                onBack,
            )
        }
    }
}

@Composable
private fun Modifier.videoStageLayout(
    columnScope: ColumnScope,
    isInPipMode: Boolean,
    isPortraitCompanion: Boolean,
    activeCompanionCollapsed: Boolean,
    isTv: Boolean,
    onVideoBoundsChanged: ((Rect) -> Unit)?,
): Modifier {
    val base = when {
        isInPipMode -> this.fillMaxSize()
        activeCompanionCollapsed -> with(columnScope) {
            this@videoStageLayout
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .weight(1f)
        }
        isPortraitCompanion -> this
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .aspectRatio(16f / 9f)
        else -> this.fillMaxSize()
    }
    if (onVideoBoundsChanged == null || isTv) return base
    val lastBounds = remember { arrayOfNulls<Rect>(1) }
    return base.trackVideoWindowBounds(lastBounds, onVideoBoundsChanged)
}

@Composable
private fun PlayerVideoStage(
    viewModel: PlayerSessionViewModel,
    activity: Activity?,
    ui: PlayerScreenUiHolders,
    gestureState: PlayerGestureState,
    stageState: PlayerStageState,
    controlsUiModel: PlayerControlsUiModel,
    controlCallbacks: PlayerControlCallbacks,
    rootFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val engine = viewModel.engine
    PlayerGestureContainer(
        gestureState = gestureState,
        config = PlayerGestureConfig(
            isTv = stageState.isTv,
            showControls = ui.showControls,
            showInfoPanel = stageState.effectiveShowInfoPanel,
            activeSideDrawerExtId = stageState.sessionState.activeSideDrawerExtId,
            isPortraitOrientation = stageState.isPortraitOrientation,
            presentation = stageState.presentation,
            longPressSpeed = stageState.longPressSpeed,
            doubleTapSeekSeconds = stageState.sessionState.doubleTapSeekSeconds,
            playbackState = stageState.state,
            chapters = stageState.chapters,
            isScreenLocked = ui.isScreenLocked,
            isInPipMode = stageState.isInPipMode,
        ),
        callbacks = PlayerGestureCallbacks(
            onToggleControls = { ui.showControls = it },
            onDismissInfoPanel = { ui.showInfoPanel = false },
            onRenewControlsDeadline = { ui.renewControlsDeadline() },
            onLockedTap = {
                ui.showUnlockPill = !ui.showUnlockPill
                if (ui.showUnlockPill) ui.unlockPillGeneration++
            },
        ),
        viewModel = viewModel,
        activity = activity,
        modifier = modifier,
    ) {
        key(stageState.activeEngineKind, stageState.engineGeneration) {
            val surfaceModifier = if (stageState.activeEngineKind == PlaybackEngineKind.MEDIA3) {
                Modifier.media3VideoAspectLayout(stageState.mediaInfo, stageState.sessionState.videoAspectMode, stageState.sessionState.activeVideoZoom)
            } else {
                Modifier.fillMaxSize()
            }
            PlayerVideoSurface(
                engine = engine,
                modifier = surfaceModifier,
                onSurfaceViewChanged = { ui.videoSurfaceView = it },
                onSurfaceViewDestroyed = { destroyed -> if (ui.videoSurfaceView === destroyed) ui.videoSurfaceView = null },
            )
        }

        val effectiveHdrDimmer = if (stageState.mediaInfo?.hdrInfo?.isHDR == true) {
            stageState.sessionState.hdrOverlayBrightness.coerceIn(0.4f, 1.0f)
        } else {
            1.0f
        }
        SideEffect { viewModel.updateEffectiveOverlayBrightness(effectiveHdrDimmer) }

        val extensionOverlayModifier = if (stageState.isPortraitOrientation && !stageState.isTv) {
            Modifier.clampedVideoContentRectLayout(stageState.mediaInfo, stageState.sessionState.videoAspectMode, stageState.sessionState.activeVideoZoom)
                .clipToBounds()
        } else {
            Modifier.fillMaxSize()
        }
        val renderSubtitleLayer: @Composable () -> Unit = {
            if (stageState.activeEngineKind == PlaybackEngineKind.MEDIA3 && stageState.media3SubEngine != null) {
                SubtitleOverlayView(
                    subtitleEngine = stageState.media3SubEngine,
                    mediaInfo = stageState.mediaInfo,
                    aspectMode = stageState.sessionState.videoAspectMode,
                    zoomFactor = stageState.sessionState.activeVideoZoom,
                    isPlaying = !stageState.state.paused && !stageState.state.buffering && stageState.state.status == PlaybackStatus.PLAYING,
                    isConstrainedMemory = viewModel.platformInfo.isConstrainedMemoryDevice,
                    frameClockAnchorProvider = { engine.frameClockAnchor.value },
                    fallbackPositionMsProvider = { engine.position.value },
                    contentVersion = stageState.subContentVersion,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        val renderExtensionOverlayLayer: @Composable () -> Unit = {
            if (!stageState.isInPipMode && stageState.sessionState.controllers.isNotEmpty()) {
                Box(modifier = extensionOverlayModifier) {
                    stageState.sessionState.controllers.values.forEach { ctrl -> ctrl.VideoOverlayContent(Modifier.fillMaxSize()) }
                }
            }
        }
        if (stageState.sessionState.extensionOverlayAboveSubtitles) {
            renderSubtitleLayer()
            renderExtensionOverlayLayer()
        } else {
            renderExtensionOverlayLayer()
            renderSubtitleLayer()
        }

        if (!stageState.isInPipMode && stageState.layoutSettled) {
            PlayerControlsLayer(
                uiModel = controlsUiModel,
                callbacks = controlCallbacks,
                positionFlow = engine.position,
                gestureState = gestureState,
                rootFocusRequester = rootFocusRequester,
                onRegisterTvScrubCanceler = { ui.activeTvScrubCanceler.value = it },
            )
            if (!ui.isScreenLocked) {
                PlayerSkipSegmentPillOverlay(
                    segment = stageState.sessionState.activeSkipSegment,
                    episodeGeneration = stageState.sessionState.episodeGeneration,
                    willJumpNextEpisode = shouldOutroSkipJumpNextEpisode(
                        endBehavior = stageState.playbackEndBehavior,
                        sleepTimerMode = stageState.sessionState.sleepTimerMode,
                        hasNextEpisode = controlsUiModel.hasNextEpisode,
                    ),
                    isTv = stageState.isTv,
                    hudVisible = ui.showControls,
                    hasAnyModal = stageState.hasAnyModal,
                    isPortraitCompanion = controlsUiModel.isPortraitCompanion,
                    rootFocusRequester = rootFocusRequester,
                    onTriggerSkip = viewModel::triggerSkipSegment,
                    onDismiss = viewModel::dismissSkipSegmentPill,
                    onTvPillFocusChanged = { ui.skipPillTvFocused = it },
                )
            }
            ui.blindSeekPreview?.let { preview ->
                val spacing = UvUDesignTokens.spacing
                GestureHint(
                    text = formatSeekPreviewLabel(preview.targetPositionMs, preview.accumulatedDeltaMs, stageState.chapters),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = if (stageState.isTv) spacing.tvOverscanVertical else 16.dp,
                            start = if (stageState.isTv) spacing.tvOverscanHorizontal else 16.dp,
                            end = if (stageState.isTv) spacing.tvOverscanHorizontal else 16.dp,
                        ),
                )
            }
            if (ui.isScreenLocked) {
                ScreenLockOverlay(
                    showUnlockPill = ui.showUnlockPill,
                    onUnlock = {
                        ui.isScreenLocked = false
                        ui.showUnlockPill = false
                        ui.renewControlsDeadline(true)
                        viewModel.showToast(context.localizedStringOrFallback(R.string.player_toast_screen_unlocked, "Screen unlocked"))
                    },
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.PlayerPortraitLayout(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    extUi: PlayerExtensionUiState,
    activeCompanionCollapsed: Boolean,
    onSelectCompanionExtId: (String) -> Unit,
) {
    PlayerPortraitCompanionPane(
        extensions = extensions,
        controllers = controllers,
        portraitCompanionExtIds = extUi.portraitCompanionExtIds,
        activeCompanionId = extUi.activePortraitCompanionExtId,
        onSelectCompanionExtId = onSelectCompanionExtId,
        collapsed = activeCompanionCollapsed,
    )
}

@Composable
private fun BoxScope.PlayerLandscapeAndTvLayout(
    viewModel: PlayerSessionViewModel,
    ui: PlayerScreenUiHolders,
    gestureState: PlayerGestureState,
    bundle: PlayerOverlayHostBundle,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val canSwitchEngineFromError = bundle.sessionState.credentialError == null &&
        isSwitchEngineEligibleError(bundle.effectiveError)
    PortraitLayoutTransitionCurtain(
        visible = bundle.curtainVisible,
        playTitle = bundle.playTitle,
        compactTopBar = bundle.curtainCompactTopBar,
        onBack = onBack,
        modifier = Modifier.fillMaxSize(),
    )
    PlayerGlobalOverlays(
        state = GlobalOverlaysState(
            sessionState = bundle.sessionState,
            state = bundle.state,
            mediaInfo = bundle.mediaInfo,
            engine = viewModel.engine,
            controllers = bundle.sessionState.controllers,
            effectiveError = bundle.effectiveError,
            showInfoPanel = bundle.effectiveShowInfoPanel,
            hasBlockingModalForAutoNext = bundle.overlayState.hostModal != HostPlayerModalKind.NONE || bundle.overlayState.hasExtensionModal,
            portraitCompanionCollapsed = bundle.portraitCompanionCollapsed,
            systemVolumePct = gestureState.systemVolumePct,
            perfMonitorOverlay = bundle.perfMonitorOverlay,
            activeEngineKind = bundle.activeEngineKind,
            isTv = bundle.isTv,
        ),
        callbacks = GlobalOverlaysCallbacks(
            onCloseSideDrawer = { viewModel.setActiveSideDrawerExtId(null) },
            onCloseInfoPanel = { ui.showInfoPanel = false },
            onRetry = { viewModel.retryCurrentPlayback() },
            onSwitchEngineFromError = if (canSwitchEngineFromError) {
                { target -> viewModel.switchSessionEngine(target, fromErrorOverlay = true) }
            } else {
                null
            },
            onTriggerAutoNextNow = viewModel::triggerAutoNextNow,
            onCancelAutoNext = { viewModel.cancelAutoNextCountdown() },
            onBack = onBack,
        ),
    )
    PlayerModalHost(
        viewModel = viewModel,
        state = ModalHostState(
            sessionState = bundle.sessionState,
            state = bundle.state,
            tracks = bundle.tracks,
            playTitle = bundle.playTitle,
            playbackEndBehavior = bundle.playbackEndBehavior,
            showSettingsSheet = ui.showSettingsSheet,
            settingsInitialPane = ui.settingsInitialPane,
            showMoreActionsDrawer = ui.showMoreActionsDrawer,
            controlsUiModel = bundle.controlsUiModel,
            mediaInfo = bundle.mediaInfo,
            hasExtensions = bundle.hasExtensions,
            activeEngineKind = bundle.activeEngineKind,
            isTv = bundle.isTv,
        ),
        callbacks = ModalHostCallbacks(
            onPlaybackEndBehaviorChange = { nextMode ->
                bundle.onPlaybackEndBehaviorChange(nextMode)
                val modeLabel = context.localizedStringOrFallback(nextMode.labelRes, nextMode.name)
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_playback_mode,
                        "Playback mode: $modeLabel",
                        modeLabel,
                    ),
                )
            },
            onDismissSettingsSheet = { ui.showSettingsSheet = false },
            onDismissMoreActionsDrawer = { ui.showMoreActionsDrawer = false },
            controlCallbacks = bundle.controlCallbacks,
            onPickExternalSubtitle = bundle.filePickers.onPickExternalSubtitle,
            onPickSecondaryLocalSubtitle = bundle.filePickers.onPickSecondaryLocalSubtitle,
            onSwitchSessionEngine = { target -> viewModel.switchSessionEngine(target, fromErrorOverlay = false) },
        ),
    )
}
