package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchDocumentTree
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchOpenDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Stable
internal class PlayerScreenUiHolders {
    var showSettingsSheet by mutableStateOf(false)
    var settingsInitialPane by mutableStateOf(PlayerSettingsPane.SUBTITLE)
    var showMoreActionsDrawer by mutableStateOf(false)
    var showInfoPanel by mutableStateOf(false)
    var showControls by mutableStateOf(true)
    var extensionOverflowMenuOpen by mutableStateOf(false)
    var isScreenLocked by mutableStateOf(false)
    var showUnlockPill by mutableStateOf(false)
    var unlockPillGeneration by mutableLongStateOf(0L)
    var screenshotInProgress by mutableStateOf(false)
    var videoSurfaceView by mutableStateOf<SurfaceView?>(null)
    var sliderDragging by mutableStateOf(false)
    var controlsInteractionGeneration by mutableLongStateOf(0L)
    var autoLandscapeAppliedGen by mutableLongStateOf(-1L)
    var landscapeEntrySource by mutableStateOf(LandscapeEntrySource.NONE)
    var backProgress by mutableFloatStateOf(0f)
    var blindSeekPreview by mutableStateOf<BlindSeekPreviewState?>(null)
    var blindSeekCommitJob by mutableStateOf<Job?>(null)
    var skipPillTvFocused by mutableStateOf(false)
    val rootFocusRequester = FocusRequester()
    val activeTvScrubCanceler: MutableState<(() -> Boolean)?> = mutableStateOf(null)

    fun renewControlsDeadline(show: Boolean = false) {
        if (show) showControls = true
        controlsInteractionGeneration++
    }
}

@Immutable
internal data class PlayerFilePickerActions(
    val onPickExternalSubtitle: (() -> Unit)?,
    val onPickSecondaryLocalSubtitle: (() -> Unit)?,
    val onAuthorizeExternalLocalFolder: (() -> Unit)? = null,
)

@Immutable
internal data class PlayerScreenPolicyParams(
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val isPortraitOrientation: Boolean,
    val isPortraitCompanion: Boolean,
    val portraitFullscreenRequested: Boolean,
    val autoLandscapeForWideVideo: Boolean,
    val effectiveError: String?,
    val extensionsReady: Boolean = true,
    val curtainVisible: Boolean = false,
)

internal data class PlayerControlsUiModelInput(
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val chapters: List<ChapterInfo>,
    val ui: PlayerScreenUiHolders,
    val overlayState: PlayerOverlayState,
    val visibleExtActions: List<ControlBarActionSlotItem>,
    val timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
    val isTv: Boolean,
    val isPortraitCompanion: Boolean,
    val portraitFullscreenRequested: Boolean,
    val longPressSpeed: Float,
    val hasOpenDocumentTreeHandler: Boolean = false,
)

internal data class PlayerControlCallbacksContext(
    val context: Context,
    val scope: CoroutineScope,
    val viewModel: PlayerSessionViewModel,
    val ui: PlayerScreenUiHolders,
    val orientationController: PortraitOrientationController,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val effectiveShowInfoPanel: Boolean,
    val hasEpisodeQueue: Boolean,
    val hasQueue: Boolean,
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val isVerticalVideo: Boolean,
    val isPortraitOrientation: Boolean,
    val handleBack: () -> Unit,
    val closeAllOtherDrawers: (Boolean) -> Unit,
    val onAuthorizeExternalLocalFolder: () -> Unit = {},
    val onMarkManualOrientation: () -> Unit,
)

internal data class PlayerBackAndKeyBinding(
    val handleBack: () -> Unit,
    val closeAllOtherDrawers: (Boolean) -> Unit,
    val handleHardwareKeyDown: (KeyEvent) -> Boolean,
)

@Composable
internal fun rememberPlayerExternalFilePickers(viewModel: PlayerSessionViewModel): PlayerFilePickerActions {
    val context = LocalContext.current
    val canPickLocalFile = remember(context) { hasOpenDocumentHandler(context) }
    val canPickLocalTree = remember(context) { hasOpenDocumentTreeHandler(context) }
    val pickSubLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.importExternalSubtitle(uri)
    }
    val pickSecondarySubLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.importSecondaryExternalSubtitle(uri)
    }
    val pickLocalFolderTreeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) viewModel.authorizeExternalLocalFolder(uri)
    }
    var pendingExtensionFileCallback by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val pickExtensionFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val callback = pendingExtensionFileCallback
        pendingExtensionFileCallback = null
        if (uri != null && callback != null) viewModel.importExtensionExternalFile(uri, callback)
    }
    LaunchedEffect(viewModel) {
        viewModel.pickLocalFileRequests.collect { request ->
            pendingExtensionFileCallback = request.onUriSelected
            safeLaunchOpenDocument(pickExtensionFileLauncher, request.mimeTypes) {
                pendingExtensionFileCallback = null
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_no_file_picker_import,
                        "No system file picker available to import external files",
                    ),
                )
            }
        }
    }
    val noSubPickerToast = {
        viewModel.showToast(
            context.localizedStringOrFallback(
                R.string.player_toast_no_file_picker_sub,
                "No system file picker available to browse subtitle files",
            ),
        )
    }
    return PlayerFilePickerActions(
        onPickExternalSubtitle = if (canPickLocalFile) {
            { safeLaunchOpenDocument(pickSubLauncher, arrayOf("*/*"), noSubPickerToast) }
        } else {
            null
        },
        onPickSecondaryLocalSubtitle = if (canPickLocalFile) {
            { safeLaunchOpenDocument(pickSecondarySubLauncher, arrayOf("*/*"), noSubPickerToast) }
        } else {
            null
        },
        onAuthorizeExternalLocalFolder = if (canPickLocalTree) {
            {
                safeLaunchDocumentTree(pickLocalFolderTreeLauncher) {
                    viewModel.showToast(
                        context.localizedStringOrFallback(
                            R.string.player_toast_no_folder_picker,
                            "No system folder picker available on this device",
                        ),
                    )
                }
            }
        } else {
            null
        },
    )
}

@Composable
internal fun PlayerAutoLandscapeAndControlEffects(
    viewModel: PlayerSessionViewModel,
    ui: PlayerScreenUiHolders,
    sessionState: PlayerSessionUiState,
    mediaInfo: MediaInfo?,
    extUi: PlayerExtensionUiState,
    gestureState: PlayerGestureState,
    overlayState: PlayerOverlayState,
    orientationController: PortraitOrientationController,
    userManuallyToggledOrientation: Boolean,
    policy: PlayerScreenPolicyParams,
) {
    LaunchedEffect(policy.isPortraitOrientation, policy.portraitFullscreenRequested) {
        if (policy.isPortraitOrientation && !policy.portraitFullscreenRequested) {
            ui.landscapeEntrySource = LandscapeEntrySource.NONE
        }
    }
    LaunchedEffect(
        policy.isTv, policy.isInPipMode, policy.extensionsReady, policy.autoLandscapeForWideVideo, sessionState.episodeGeneration,
        mediaInfo?.width, mediaInfo?.height, mediaInfo?.rotation, mediaInfo?.pixelWidthHeightRatio,
        extUi.anyPortraitCompanion, policy.isPortraitOrientation, userManuallyToggledOrientation,
    ) {
        if (shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = policy.isTv,
                    isInPipMode = policy.isInPipMode,
                    autoLandscapeForWideVideo = policy.autoLandscapeForWideVideo,
                    anyPortraitCompanion = extUi.anyPortraitCompanion,
                    userManuallyToggledOrientation = userManuallyToggledOrientation,
                    isPortraitOrientation = policy.isPortraitOrientation,
                    videoWidth = mediaInfo?.effectiveDisplayWidth ?: 0,
                    videoHeight = mediaInfo?.effectiveDisplayHeight ?: 0,
                    alreadyAppliedForEpisode = ui.autoLandscapeAppliedGen == sessionState.episodeGeneration,
                    extensionsReady = policy.extensionsReady,
                ),
            )
        ) {
            ui.autoLandscapeAppliedGen = sessionState.episodeGeneration
            ui.landscapeEntrySource = LandscapeEntrySource.AUTO_WIDE
            orientationController.enterFullscreen()
        }
    }
    LaunchedEffect(policy.isTv, policy.isPortraitCompanion, policy.effectiveError) {
        if (ui.isScreenLocked && (policy.isTv || policy.isPortraitCompanion || policy.effectiveError != null)) {
            ui.isScreenLocked = false
            ui.showUnlockPill = false
        }
    }
    LaunchedEffect(ui.showUnlockPill, ui.unlockPillGeneration, ui.isScreenLocked) {
        if (ui.isScreenLocked && ui.showUnlockPill) {
            delay(3_000L)
            ui.showUnlockPill = false
        }
    }
    LaunchedEffect(
        policy.isTv, policy.curtainVisible, ui.showControls, ui.controlsInteractionGeneration,
        overlayState.hasAnyModal, ui.extensionOverflowMenuOpen,
    ) {
        if (ui.showControls && !policy.curtainVisible && !overlayState.hasAnyModal && !ui.extensionOverflowMenuOpen) {
            val timeoutGeneration = ui.controlsInteractionGeneration
            delay(if (policy.isTv) 8_000L else 5_000L)
            if (shouldHidePlayerControls(timeoutGeneration, ui.controlsInteractionGeneration, gestureState.isGestureActive || ui.sliderDragging)) {
                ui.showControls = false
            }
        }
    }
    LaunchedEffect(policy.isTv, extUi.anyExtensionModal) {
        if (extUi.anyExtensionModal) {
            viewModel.cancelAutoNextCountdown()
            ui.showSettingsSheet = false
            ui.showMoreActionsDrawer = false
            ui.showInfoPanel = false
            viewModel.setShowEpisodeSheet(false)
            viewModel.setShowSiblingSubDialog(false)
        }
    }
    LaunchedEffect(overlayState.hasAutoNextCountdown, overlayState.hostModal, overlayState.showInfoPanel, overlayState.hasExtensionModal) {
        if (overlayState.hasAutoNextCountdown &&
            (overlayState.hostModal != HostPlayerModalKind.NONE || overlayState.showInfoPanel || overlayState.hasExtensionModal)
        ) {
            viewModel.cancelAutoNextCountdown()
        }
    }
}

@Composable
internal fun rememberPlayerBackAndKeyBinding(
    viewModel: PlayerSessionViewModel,
    ui: PlayerScreenUiHolders,
    sessionState: PlayerSessionUiState,
    state: PlayerState,
    mediaInfo: MediaInfo?,
    extUi: PlayerExtensionUiState,
    overlayState: PlayerOverlayState,
    orientationController: PortraitOrientationController,
    policy: PlayerScreenPolicyParams,
    onMarkManualOrientation: () -> Unit,
    onRegisterKeyEventHandler: (((KeyEvent) -> Boolean) -> Unit)?,
    onBack: () -> Unit,
): PlayerBackAndKeyBinding {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val closeAllOtherDrawers: (Boolean) -> Unit = { keepInfoPanel ->
        viewModel.cancelAutoNextCountdown()
        ui.showSettingsSheet = false
        ui.showMoreActionsDrawer = false
        if (!keepInfoPanel) ui.showInfoPanel = false
        viewModel.setShowEpisodeSheet(false)
        viewModel.setShowSiblingSubDialog(false)
        viewModel.setActiveSideDrawerExtId(null)
        sessionState.controllers.values.forEach { runCatching { it.requestCloseModal() } }
    }
    val closeTopOverlay: () -> Boolean = {
        executeTopOverlayClose(
            OverlayCloseContext(
                overlayState = overlayState,
                controllers = sessionState.controllers,
                onCloseSideDrawer = { viewModel.setActiveSideDrawerExtId(null) },
                onCloseInfoPanel = { ui.showInfoPanel = false },
                onCloseSettings = { ui.showSettingsSheet = false },
                onCloseEpisodeQueue = { viewModel.setShowEpisodeSheet(false) },
                onCloseSiblingSubs = { viewModel.setShowSiblingSubDialog(false) },
                onCloseMoreActions = { ui.showMoreActionsDrawer = false },
                onCloseAutoNextCountdown = { viewModel.cancelAutoNextCountdown() },
                onDismissSkipSegmentPill = {
                    val wasFocused = ui.skipPillTvFocused
                    ui.skipPillTvFocused = false
                    viewModel.dismissSkipSegmentPill()
                    if (wasFocused && policy.isTv && !ui.showControls) {
                        runCatching { ui.rootFocusRequester.requestFocus() }
                    }
                },
                onClosePlaybackError = onBack,
            ),
        )
    }
    val willReturnToPortraitOnBack = shouldBackReturnToPortrait(
        isTv = policy.isTv,
        isInPipMode = policy.isInPipMode,
        isPortraitOrientation = policy.isPortraitOrientation,
        anyPortraitCompanion = extUi.anyPortraitCompanion,
        portraitFullscreenRequested = policy.portraitFullscreenRequested,
        landscapeEntrySource = ui.landscapeEntrySource,
    )
    val handleBack: () -> Unit = {
        when {
            ui.isScreenLocked -> {
                ui.showUnlockPill = true
                ui.unlockPillGeneration++
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_screen_locked_hint,
                        "Screen is locked. Tap the unlock button on the left.",
                    ),
                )
            }
            closeTopOverlay() -> Unit
            willReturnToPortraitOnBack -> {
                onMarkManualOrientation()
                ui.landscapeEntrySource = LandscapeEntrySource.NONE
                orientationController.exitFullscreen()
            }
            else -> onBack()
        }
    }
    val predictiveBackEnabled = shouldEnablePlayerPredictiveBack(
        isTv = policy.isTv,
        hasAnyModal = overlayState.hasCloseableOverlay,
        isScreenLocked = ui.isScreenLocked,
        willReturnToPortrait = willReturnToPortraitOnBack,
    )
    LaunchedEffect(predictiveBackEnabled) { if (!predictiveBackEnabled) ui.backProgress = 0f }
    PredictiveBackHandler(enabled = predictiveBackEnabled) { progressFlow ->
        try {
            progressFlow.collect { backEvent -> ui.backProgress = backEvent.progress.coerceIn(0f, 1f) }
            ui.backProgress = 0f
            handleBack()
        } catch (cancelled: CancellationException) {
            ui.backProgress = 0f
            throw cancelled
        }
    }
    AppBackHandler(
        enabled = !predictiveBackEnabled && (ui.isScreenLocked || overlayState.hasCloseableOverlay || willReturnToPortraitOnBack),
        onBack = handleBack,
    )
    DisposableEffect(Unit) {
        onDispose {
            ui.blindSeekCommitJob?.cancel()
            ui.blindSeekCommitJob = null
        }
    }
    val cancelBlindSeek: () -> Boolean = {
        if (ui.blindSeekPreview != null || ui.blindSeekCommitJob != null) {
            ui.blindSeekCommitJob?.cancel()
            ui.blindSeekCommitJob = null
            ui.blindSeekPreview = null
            true
        } else {
            false
        }
    }
    val stepBlindSeek: (Long) -> Unit = { deltaMs ->
        ui.blindSeekPreview = stepBlindSeekPreview(ui.blindSeekPreview, viewModel.engine.position.value, state.durationMs, deltaMs)
        ui.blindSeekCommitJob?.cancel()
        ui.blindSeekCommitJob = scope.launch {
            delay(300L)
            val committed = ui.blindSeekPreview ?: return@launch
            ui.blindSeekPreview = null
            ui.blindSeekCommitJob = null
            viewModel.performSeekTo(committed.targetPositionMs)
        }
    }
    val handleHardwareKeyDown = buildPlayerHardwareKeyHandler(
        HardwareKeyHandlerDeps(
            context = context,
            viewModel = viewModel,
            ui = ui,
            sessionState = sessionState,
            state = state,
            mediaInfo = mediaInfo,
            overlayState = overlayState,
            isTv = policy.isTv,
            stepBlindSeek = stepBlindSeek,
            cancelBlindSeek = cancelBlindSeek,
            closeAllOtherDrawers = closeAllOtherDrawers,
            closeTopOverlay = closeTopOverlay,
            onBack = onBack,
        ),
    )
    val latestHandleHardwareKeyDown by rememberUpdatedState(handleHardwareKeyDown)
    DisposableEffect(onRegisterKeyEventHandler) {
        onRegisterKeyEventHandler?.invoke { event -> latestHandleHardwareKeyDown(event) }
        onDispose { onRegisterKeyEventHandler?.invoke { false } }
    }
    return PlayerBackAndKeyBinding(handleBack, closeAllOtherDrawers, handleHardwareKeyDown)
}

private data class HardwareKeyHandlerDeps(
    val context: Context,
    val viewModel: PlayerSessionViewModel,
    val ui: PlayerScreenUiHolders,
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val mediaInfo: MediaInfo?,
    val overlayState: PlayerOverlayState,
    val isTv: Boolean,
    val stepBlindSeek: (Long) -> Unit,
    val cancelBlindSeek: () -> Boolean,
    val closeAllOtherDrawers: (Boolean) -> Unit,
    val closeTopOverlay: () -> Boolean,
    val onBack: () -> Unit,
)

private fun buildPlayerHardwareKeyHandler(deps: HardwareKeyHandlerDeps): (KeyEvent) -> Boolean = { keyEvent ->
    dispatchPlayerHardwareKeyDown(
        HardwareKeyDispatchContext(
            keyEvent = keyEvent,
            viewModel = deps.viewModel,
            sessionState = deps.sessionState,
            state = deps.state,
            showControls = deps.ui.showControls,
            overlayState = deps.overlayState,
            hasPendingBlindSeek = deps.ui.blindSeekPreview != null,
            isSkipPillTvFocused = deps.isTv && deps.ui.skipPillTvFocused,
            onTriggerSkipSegmentPill = {
                deps.sessionState.activeSkipSegment?.let(deps.viewModel::triggerSkipSegment)
            },
            onClearSkipPillFocus = {
                deps.ui.skipPillTvFocused = false
                if (deps.isTv && !deps.ui.showControls) {
                    runCatching { deps.ui.rootFocusRequester.requestFocus() }
                }
            },
            onStepBlindSeek = deps.stepBlindSeek,
            onCancelBlindSeek = deps.cancelBlindSeek,
            onStopAndExit = deps.onBack,
            onSetShowControls = { deps.ui.showControls = it },
            onSetShowInfoPanel = { open ->
                if (open) {
                    if (deps.mediaInfo == null) {
                        deps.viewModel.showToast(
                            deps.context.localizedStringOrFallback(R.string.player_toast_media_info_loading, "Loading media info…"),
                        )
                    } else {
                        deps.closeAllOtherDrawers(true)
                        deps.ui.showInfoPanel = true
                    }
                } else {
                    deps.ui.showInfoPanel = false
                }
            },
            onCloseTopOverlay = deps.closeTopOverlay,
            onCancelActiveScrub = { deps.ui.activeTvScrubCanceler.value?.invoke() == true },
            onRenewControlsDeadline = deps.ui::renewControlsDeadline,
        ),
    )
}

@Composable
internal fun PlayerThumbnailCaptureEffects(
    viewModel: PlayerSessionViewModel,
    sessionState: PlayerSessionUiState,
    state: PlayerState,
    mediaInfo: MediaInfo?,
    tracks: TrackList,
    videoSurfaceView: SurfaceView?,
) {
    val context = LocalContext.current
    val engine = viewModel.engine
    val thumbnailStore = remember(context) { PlaybackThumbnailStoreProvider.get(context.applicationContext) }
    val thumbnailGate = remember { ThumbnailCaptureGate() }
    val activeRecordKey = sessionState.prepared?.recordKey
    val hasValidVideoFrame = (
        ((mediaInfo?.width ?: 0) > 0 && (mediaInfo?.height ?: 0) > 0) ||
            ((videoSurfaceView?.width ?: 0) > 0 && state.durationMs > 0L && tracks.video.isNotEmpty())
        ) &&
        (state.status == PlaybackStatus.READY || state.status == PlaybackStatus.PLAYING || state.status == PlaybackStatus.PAUSED)

    val latestCaptureThumbnail by rememberUpdatedState { recordKey: String?, positionMs: Long, force: Boolean ->
        if (!sessionState.recordPlaybackHistory) return@rememberUpdatedState
        val curState = engine.state.value
        val curInfo = engine.mediaInfo.value
        val surface = videoSurfaceView
        if (!recordKey.isNullOrBlank() &&
            surface != null &&
            (((curInfo?.width ?: 0) > 0 && (curInfo?.height ?: 0) > 0) ||
                (surface.width > 0 && curState.durationMs > 0L && engine.tracks.value.video.isNotEmpty())) &&
            (curState.status == PlaybackStatus.READY || curState.status == PlaybackStatus.PLAYING || curState.status == PlaybackStatus.PAUSED)
        ) {
            if (thumbnailGate.tryAcquire(recordKey, positionMs, SystemClock.uptimeMillis(), force = force)) {
                val submitted = requestVideoThumbnailFrame(
                    surfaceView = surface,
                    onCaptured = { bitmap -> thumbnailStore.saveBitmapAsync(recordKey, bitmap) },
                    onFinished = { ok -> thumbnailGate.onFinished(recordKey, positionMs, SystemClock.uptimeMillis(), ok) },
                )
                if (!submitted) thumbnailGate.onFinished(recordKey, positionMs, SystemClock.uptimeMillis(), succeeded = false)
            }
        }
    }
    DisposableEffect(viewModel) {
        viewModel.onRequestThumbnailCapture = { key, pos, force ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                latestCaptureThumbnail(key, pos, force)
            } else {
                Handler(Looper.getMainLooper()).post { latestCaptureThumbnail(key, pos, force) }
            }
        }
        onDispose { viewModel.onRequestThumbnailCapture = null }
    }
    LaunchedEffect(activeRecordKey, hasValidVideoFrame, videoSurfaceView, state.status, state.paused, sessionState.recordPlaybackHistory) {
        if (!sessionState.recordPlaybackHistory || activeRecordKey.isNullOrBlank() || !hasValidVideoFrame || videoSurfaceView == null) return@LaunchedEffect
        if (state.paused && state.status == PlaybackStatus.PAUSED) {
            latestCaptureThumbnail(activeRecordKey, engine.position.value, false)
            return@LaunchedEffect
        }
        if (!state.paused && (state.status == PlaybackStatus.PLAYING || state.status == PlaybackStatus.READY)) {
            if (!thumbnailGate.hasCaptured(activeRecordKey)) {
                delay(3_500L)
                latestCaptureThumbnail(activeRecordKey, engine.position.value, false)
            }
            while (true) {
                delay(30_000L)
                latestCaptureThumbnail(activeRecordKey, engine.position.value, false)
            }
        }
    }
    LaunchedEffect(viewModel, activeRecordKey, hasValidVideoFrame, sessionState.recordPlaybackHistory) {
        if (!sessionState.recordPlaybackHistory || activeRecordKey.isNullOrBlank() || !hasValidVideoFrame) return@LaunchedEffect
        viewModel.seekEvents.collectLatest { targetPosMs ->
            delay(600L)
            latestCaptureThumbnail(activeRecordKey, targetPosMs, false)
        }
    }
}

internal fun buildPlayerOverlayState(
    sessionState: PlayerSessionUiState,
    ui: PlayerScreenUiHolders,
    effectiveShowInfoPanel: Boolean,
    anyExtensionModal: Boolean,
    effectiveError: String?,
): PlayerOverlayState {
    val hostModal = when {
        sessionState.activeSideDrawerExtId != null -> HostPlayerModalKind.SIDE_DRAWER
        ui.showSettingsSheet -> HostPlayerModalKind.SETTINGS
        sessionState.showEpisodeSheet -> HostPlayerModalKind.EPISODE_QUEUE
        sessionState.showSiblingSubDialog -> HostPlayerModalKind.SIBLING_SUBS
        ui.showMoreActionsDrawer -> HostPlayerModalKind.MORE_ACTIONS
        else -> HostPlayerModalKind.NONE
    }
    return PlayerOverlayState(
        hostModal = hostModal,
        activeSideDrawerExtId = sessionState.activeSideDrawerExtId,
        showInfoPanel = effectiveShowInfoPanel,
        hasExtensionModal = anyExtensionModal,
        hasAutoNextCountdown = sessionState.autoNextCountdownSec != null,
        hasSkipSegmentPill = sessionState.activeSkipSegment != null,
        hasPlaybackError = effectiveError != null,
    )
}

internal fun buildPlayerControlsUiModel(input: PlayerControlsUiModelInput): PlayerControlsUiModel {
    val playTitle = input.sessionState.prepared?.playTitle ?: input.sessionState.currentRequest?.title.orEmpty()
    val playbackQueue = input.sessionState.queue
    val queueIndex = playbackQueue?.currentIndex ?: -1
    val queueSize = playbackQueue?.items?.size ?: 0
    val screenshotEnabled = input.ui.videoSurfaceView != null && (
        input.state.status == PlaybackStatus.READY ||
            input.state.status == PlaybackStatus.PLAYING ||
            input.state.status == PlaybackStatus.PAUSED ||
            input.state.status == PlaybackStatus.ENDED
        )
    return PlayerControlsUiModel(
        isTv = input.isTv,
        showControls = input.ui.showControls && !input.ui.isScreenLocked,
        hasAnyModal = input.overlayState.hasAnyModal,
        state = input.state,
        mediaInfo = input.mediaInfo,
        playTitle = playTitle,
        showInfoPanel = input.overlayState.showInfoPanel,
        screenshotEnabled = screenshotEnabled,
        screenshotInProgress = input.ui.screenshotInProgress,
        isPortraitCompanion = input.isPortraitCompanion,
        portraitFullscreenRequested = input.portraitFullscreenRequested,
        longPressSpeed = input.longPressSpeed,
        visibleExtensionActions = input.visibleExtActions,
        queueIndex = queueIndex,
        queueSize = queueSize,
        hasPreviousEpisode = input.sessionState.hasPreviousEpisode,
        hasNextEpisode = input.sessionState.hasNextEpisode,
        chapters = input.chapters,
        videoAspectMode = input.sessionState.videoAspectMode,
        activeVideoZoom = input.sessionState.activeVideoZoom,
        isScreenLocked = input.ui.isScreenLocked,
        sleepTimerMode = input.sessionState.sleepTimerMode,
        sleepTimerRemainingSec = input.sessionState.sleepTimerRemainingSec,
        timelineDensityCurve = input.timelineDensityCurve,
        abLoopState = input.sessionState.abLoopState,
        folderPrefs = input.sessionState.folderPrefs,
        canPersistFolderPrefs = input.sessionState.canPersistFolderPrefs,
        autoSkipIntro = input.sessionState.autoSkipIntro,
        autoSkipOutro = input.sessionState.autoSkipOutro,
        canAuthorizeExternalLocalFolder = shouldShowAuthorizeExternalLocalFolder(
            hasQueue = playbackQueue != null,
            sourceKind = input.sessionState.prepared?.sourceKind ?: input.sessionState.currentRequest?.sourceKind,
            contentUri = input.sessionState.prepared?.contentUri ?: input.sessionState.currentRequest?.contentUri,
            hasOpenDocumentTreeHandler = input.hasOpenDocumentTreeHandler,
        ),
    )
}

internal fun buildPlayerControlCallbacks(ctx: PlayerControlCallbacksContext): PlayerControlCallbacks {
    val openSettingsAt: (PlayerSettingsPane) -> Unit = { pane ->
        ctx.closeAllOtherDrawers(false)
        ctx.ui.settingsInitialPane = pane
        ctx.ui.showSettingsSheet = true
    }
    return PlayerControlCallbacks(
        onBack = ctx.handleBack,
        onPlayPause = { if (ctx.state.paused) ctx.viewModel.requestPlay() else ctx.viewModel.requestPause() },
        onSeek = ctx.viewModel::performSeekTo,
        onSeekByDelta = { deltaMs ->
            val target = (ctx.viewModel.engine.position.value + deltaMs).coerceIn(0L, ctx.state.durationMs.coerceAtLeast(0L))
            ctx.viewModel.performSeekTo(target)
        },
        onSliderDraggingChange = { dragging ->
            ctx.ui.sliderDragging = dragging
            ctx.viewModel.setUserScrubbing(dragging)
        },
        onCaptureScreenshot = { launchPlayerScreenshotCapture(ctx.context, ctx.scope, ctx.viewModel, ctx.ui) },
        onOpenSettings = { openSettingsAt(PlayerSettingsPane.SUBTITLE) },
        onOpenSettingsPane = openSettingsAt,
        onOpenMoreActions = {
            ctx.closeAllOtherDrawers(false)
            ctx.ui.showMoreActionsDrawer = true
        },
        onToggleInfo = {
            if (ctx.effectiveShowInfoPanel) {
                ctx.ui.showInfoPanel = false
            } else if (ctx.mediaInfo == null) {
                ctx.viewModel.showToast(ctx.context.localizedStringOrFallback(R.string.player_toast_media_info_loading, "Loading media info…"))
            } else {
                ctx.closeAllOtherDrawers(false)
                ctx.ui.showInfoPanel = true
            }
        },
        onOpenEpisodeQueue = if (ctx.hasQueue) {
            {
                ctx.closeAllOtherDrawers(false)
                ctx.viewModel.setShowEpisodeSheet(true)
            }
        } else {
            null
        },
        onPreviousEpisode = if (ctx.hasEpisodeQueue) ctx.viewModel::selectPreviousEpisode else null,
        onNextEpisode = if (ctx.hasEpisodeQueue) ctx.viewModel::selectNextEpisode else null,
        onToggleFullscreen = if (!ctx.isTv && !ctx.isInPipMode && !(ctx.isVerticalVideo && ctx.isPortraitOrientation)) {
            {
                ctx.onMarkManualOrientation()
                if (!ctx.isPortraitOrientation) {
                    ctx.ui.landscapeEntrySource = LandscapeEntrySource.NONE
                    ctx.orientationController.exitFullscreen()
                } else {
                    ctx.ui.landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN
                    ctx.orientationController.enterFullscreen()
                }
            }
        } else {
            null
        },
        onToggleScreenLock = {
            ctx.ui.isScreenLocked = !ctx.ui.isScreenLocked
            if (ctx.ui.isScreenLocked) {
                ctx.closeAllOtherDrawers(false)
                ctx.ui.showControls = false
                ctx.ui.showUnlockPill = true
                ctx.ui.unlockPillGeneration++
                ctx.viewModel.showToast(ctx.context.localizedStringOrFallback(R.string.player_toast_screen_locked, "Screen locked"))
            } else {
                ctx.ui.showUnlockPill = false
                ctx.ui.renewControlsDeadline(true)
                ctx.viewModel.showToast(ctx.context.localizedStringOrFallback(R.string.player_toast_screen_unlocked, "Screen unlocked"))
            }
        },
        onResetPinchZoom = ctx.viewModel::resetPinchZoom,
        onSelectVideoAspectMode = ctx.viewModel::selectVideoAspectMode,
        onSelectSleepTimer = ctx.viewModel::setSleepTimer,
        onSeekToChapter = ctx.viewModel::seekToChapter,
        onAutoSkipIntroChange = ctx.viewModel::setAutoSkipIntro,
        onAutoSkipOutroChange = ctx.viewModel::setAutoSkipOutro,
        onMarkFolderIntroEnd = ctx.viewModel::markCurrentAsFolderIntroEnd,
        onMarkFolderOutroStart = ctx.viewModel::markCurrentAsFolderOutroStart,
        onClearFolderSkipPrefs = ctx.viewModel::clearFolderSkipPrefs,
        onSetAbLoopPointA = ctx.viewModel::setAbLoopPointA,
        onSetAbLoopPointB = ctx.viewModel::setAbLoopPointB,
        onClearAbLoop = ctx.viewModel::clearAbLoop,
        onAuthorizeExternalLocalFolder = ctx.onAuthorizeExternalLocalFolder,
        onTriggerExtensionAction = { slot ->
            if (slot.action.opensSideDrawer) {
                ctx.closeAllOtherDrawers(false)
                ctx.viewModel.setActiveSideDrawerExtId(slot.extensionId)
            }
            runCatching { slot.action.onClick() }
            ctx.ui.renewControlsDeadline(false)
        },
        onRenewControlsDeadline = ctx.ui::renewControlsDeadline,
        onExtensionMenuExpandedChange = { ctx.ui.extensionOverflowMenuOpen = it },
    )
}

internal fun launchPlayerScreenshotCapture(
    context: Context,
    scope: CoroutineScope,
    viewModel: PlayerSessionViewModel,
    ui: PlayerScreenUiHolders,
) {
    if (ui.screenshotInProgress) return
    ui.screenshotInProgress = true
    scope.launch {
        val result = runSuspendCatching {
            captureAndroidVideoScreenshot(
                context = context,
                surfaceView = ui.videoSurfaceView ?: error(
                    context.localizedStringOrFallback(R.string.player_err_surface_not_created, "Video surface not ready"),
                ),
                isConstrainedMemory = viewModel.platformInfo.isConstrainedMemoryDevice,
            )
        }
        viewModel.showToast(
            result.fold(
                onSuccess = { path ->
                    context.localizedStringOrFallback(R.string.player_toast_screenshot_saved, "Screenshot saved: $path", path)
                },
                onFailure = { err ->
                    val detail = err.message ?: context.localizedStringOrFallback(R.string.player_err_unknown, "Unknown error")
                    context.localizedStringOrFallback(R.string.player_toast_screenshot_failed, "Screenshot failed: $detail", detail)
                },
            ),
        )
        ui.screenshotInProgress = false
    }
}

/** Media3 SurfaceView 零图层精确宽高比/裁剪/缩放布局（严禁使用 graphicsLayer/clip 破坏 SurfaceView 硬件打洞）。 */
internal fun Modifier.media3VideoAspectLayout(
    mediaInfo: MediaInfo?,
    aspectMode: VideoAspectMode,
    zoomFactor: Float,
): Modifier = layout { measurable, constraints ->
    val cw = constraints.maxWidth.coerceAtLeast(1)
    val ch = constraints.maxHeight.coerceAtLeast(1)
    val rect = computeVideoContentRect(
        containerWidth = cw,
        containerHeight = ch,
        videoWidth = mediaInfo?.width ?: 0,
        videoHeight = mediaInfo?.height ?: 0,
        pixelWidthHeightRatio = mediaInfo?.pixelWidthHeightRatio ?: 1.0f,
        rotationDegrees = mediaInfo?.rotation ?: 0,
        aspectMode = aspectMode,
        zoomFactor = zoomFactor,
    )
    val placeable = measurable.measure(Constraints.fixed(rect.width.roundToInt().coerceAtLeast(1), rect.height.roundToInt().coerceAtLeast(1)))
    layout(cw, ch) { placeable.place(rect.left.roundToInt(), rect.top.roundToInt()) }
}

/** 竖屏模式下将弹幕等扩展覆盖层精准框定于实际视频内容区并与容器 `[0..cw, 0..ch]` 求交，防 FILL/缩放溢出。 */
internal fun Modifier.clampedVideoContentRectLayout(
    mediaInfo: MediaInfo?,
    aspectMode: VideoAspectMode,
    zoomFactor: Float,
): Modifier = layout { measurable, constraints ->
    val cw = constraints.maxWidth.coerceAtLeast(1)
    val ch = constraints.maxHeight.coerceAtLeast(1)
    val rect = computeVideoContentRect(
        containerWidth = cw,
        containerHeight = ch,
        videoWidth = mediaInfo?.width ?: 0,
        videoHeight = mediaInfo?.height ?: 0,
        pixelWidthHeightRatio = mediaInfo?.pixelWidthHeightRatio ?: 1.0f,
        rotationDegrees = mediaInfo?.rotation ?: 0,
        aspectMode = aspectMode,
        zoomFactor = zoomFactor,
    )
    val left = rect.left.roundToInt().coerceIn(0, cw)
    val top = rect.top.roundToInt().coerceIn(0, ch)
    val right = rect.right.roundToInt().coerceIn(left, cw)
    val bottom = rect.bottom.roundToInt().coerceIn(top, ch)
    val placeable = measurable.measure(Constraints.fixed((right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1)))
    layout(cw, ch) { placeable.place(left, top) }
}

internal fun Modifier.trackVideoWindowBounds(
    lastBounds: Array<Rect?>,
    onVideoBoundsChanged: (Rect) -> Unit,
): Modifier = onGloballyPositioned { coords ->
    val b = coords.boundsInWindow()
    if (b.width > 0f && b.height > 0f) {
        val rect = Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt())
        if (lastBounds[0] != rect) {
            lastBounds[0] = rect
            onVideoBoundsChanged(rect)
        }
    }
}
