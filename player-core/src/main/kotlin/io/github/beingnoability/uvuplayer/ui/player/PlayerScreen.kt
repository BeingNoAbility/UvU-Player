package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.res.Configuration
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
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import kotlin.math.roundToInt
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchOpenDocument
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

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
    speedPresets: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f),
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

    val engine = viewModel.engine
    val activeEngineKind by viewModel.activeEngineKind.collectAsStateWithLifecycle()
    val engineGeneration by viewModel.engineGeneration.collectAsStateWithLifecycle()
    val sessionState by viewModel.uiState.collectAsStateWithLifecycle()
    val state by viewModel.engineState.collectAsStateWithLifecycle()
    val mediaInfo by viewModel.mediaInfo.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val extensions by PlayerExtensionHost.extensions.collectAsStateWithLifecycle()
    val media3SubEngine by engine.activeMedia3SubtitleEngine.collectAsStateWithLifecycle()
    val subContentVersion = media3SubEngine?.contentVersion?.collectAsStateWithLifecycle()?.value ?: 0L

    val playTitle = sessionState.prepared?.playTitle ?: sessionState.currentRequest?.title.orEmpty()
    val playbackQueue = sessionState.queue
    val controllers = sessionState.controllers
    val effectiveError = sessionState.credentialError ?: state.error

    var showSettingsSheet by remember { mutableStateOf(false) }
    var settingsInitialPane by remember { mutableStateOf(PlayerSettingsPane.SUBTITLE) }
    var showMoreActionsDrawer by remember { mutableStateOf(false) }
    var showInfoPanel by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var extensionOverflowMenuOpen by remember { mutableStateOf(false) }
    var isScreenLocked by remember { mutableStateOf(false) }
    var showUnlockPill by remember { mutableStateOf(false) }
    var unlockPillGeneration by remember { mutableLongStateOf(0L) }
    var screenshotInProgress by remember { mutableStateOf(false) }
    var videoSurfaceView by remember { mutableStateOf<SurfaceView?>(null) }
    var sliderDragging by remember { mutableStateOf(false) }
    var controlsInteractionGeneration by remember { mutableLongStateOf(0L) }

    fun renewControlsDeadline(show: Boolean = false) {
        if (show) showControls = true
        controlsInteractionGeneration++
    }

    val gestureState = rememberPlayerGestureState()
    PlayerWindowSideEffects(
        activity = activity,
        lifecycleOwner = lifecycleOwner,
        viewModel = viewModel,
        state = state,
        mediaInfo = mediaInfo,
        isTv = isTv,
        tvRefreshRateMode = sessionState.tvRefreshRateMode,
        activeEngineKind = activeEngineKind,
        videoSurfaceView = videoSurfaceView,
    )

    // 外部字幕与插件文件选择桥接
    val canPickLocalFile = remember(context) {
        io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler(context)
    }
    val pickSubLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.importExternalSubtitle(uri)
    }
    val pickSecondarySubLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.importSecondaryExternalSubtitle(uri)
    }
    var pendingExtensionFileCallback by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val pickExtensionFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val callback = pendingExtensionFileCallback
        pendingExtensionFileCallback = null
        if (uri != null && callback != null) {
            viewModel.importExtensionExternalFile(uri, callback)
        }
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

    // 竖屏全屏切换与自动释放方向锁（PiP 态严格禁止修改 requestedOrientation 防窗口震荡）
    val orientationController = rememberPortraitOrientationController(
        activity = activity,
        orientation = configuration.orientation,
        isInPipMode = isInPipMode,
    )
    val portraitFullscreenRequested = orientationController.fullscreenRequested

    // 扩展状态与布局表现模式
    val extUi = rememberPlayerExtensionUiState(
        extensions = extensions,
        controllers = controllers,
        selectedPortraitCompanionExtId = sessionState.selectedPortraitCompanionExtId,
    )
    val isPortraitOrientation = configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    val isVerticalVideo = mediaInfo?.isVerticalVideo == true
    val presentation = resolvePlayerPresentation(
        hasPortraitCompanion = extUi.anyPortraitCompanion,
        fullscreenRequested = portraitFullscreenRequested,
        isPortraitOrientation = isPortraitOrientation,
        isTv = isTv,
        isInPipMode = isInPipMode,
        isVerticalVideo = isVerticalVideo,
    )
    val isPortraitCompanion = presentation == PlayerPresentation.PORTRAIT_COMPANION
    val activeCompanionCollapsed = isPortraitCompanion && extUi.activePortraitCompanionCollapsed

    // 横屏视频自动横屏：仅对校正后 effectiveDisplayWidth > effectiveDisplayHeight 且无竖屏伴随区生效；竖屏收起评论绝不强切横屏
    var autoLandscapeAppliedGen by remember { mutableLongStateOf(-1L) }
    var userManuallyToggledOrientation by remember(sessionState.episodeGeneration) { mutableStateOf(false) }
    var landscapeEntrySource by remember { mutableStateOf(LandscapeEntrySource.NONE) }
    LaunchedEffect(isPortraitOrientation, portraitFullscreenRequested) {
        if (isPortraitOrientation && !portraitFullscreenRequested) {
            landscapeEntrySource = LandscapeEntrySource.NONE
        }
    }
    LaunchedEffect(
        isTv,
        isInPipMode,
        autoLandscapeForWideVideo,
        sessionState.episodeGeneration,
        mediaInfo?.width,
        mediaInfo?.height,
        mediaInfo?.rotation,
        mediaInfo?.pixelWidthHeightRatio,
        extUi.anyPortraitCompanion,
        isPortraitOrientation,
        userManuallyToggledOrientation,
    ) {
        if (shouldAutoEnterLandscapeForWideVideo(
                isTv = isTv,
                isInPipMode = isInPipMode,
                autoLandscapeForWideVideo = autoLandscapeForWideVideo,
                anyPortraitCompanion = extUi.anyPortraitCompanion,
                userManuallyToggledOrientation = userManuallyToggledOrientation,
                isPortraitOrientation = isPortraitOrientation,
                videoWidth = mediaInfo?.effectiveDisplayWidth ?: 0,
                videoHeight = mediaInfo?.effectiveDisplayHeight ?: 0,
                alreadyAppliedForEpisode = autoLandscapeAppliedGen == sessionState.episodeGeneration,
            )
        ) {
            autoLandscapeAppliedGen = sessionState.episodeGeneration
            landscapeEntrySource = LandscapeEntrySource.AUTO_WIDE
            orientationController.enterFullscreen()
        }
    }
    val visibleDeclarativeExtensionActions = remember(
        extUi.declarativeExtensionActions,
        presentation,
        extUi.portraitCompanionExtIds,
    ) {
        filterControlBarActionsForPresentation(
            actions = extUi.declarativeExtensionActions,
            presentation = presentation,
            portraitCompanionExtIds = extUi.portraitCompanionExtIds.toSet(),
        )
    }

    val hostModal = when {
        sessionState.activeSideDrawerExtId != null -> HostPlayerModalKind.SIDE_DRAWER
        showSettingsSheet -> HostPlayerModalKind.SETTINGS
        sessionState.showEpisodeSheet -> HostPlayerModalKind.EPISODE_QUEUE
        sessionState.showSiblingSubDialog -> HostPlayerModalKind.SIBLING_SUBS
        showMoreActionsDrawer -> HostPlayerModalKind.MORE_ACTIONS
        else -> HostPlayerModalKind.NONE
    }
    val effectiveShowInfoPanel = showInfoPanel && mediaInfo != null
    val overlayState = PlayerOverlayState(
        hostModal = hostModal,
        activeSideDrawerExtId = sessionState.activeSideDrawerExtId,
        showInfoPanel = effectiveShowInfoPanel,
        hasExtensionModal = extUi.anyExtensionModal,
        hasAutoNextCountdown = sessionState.autoNextCountdownSec != null,
        hasPlaybackError = effectiveError != null,
    )

    // 报错、切回竖屏伴随态或 TV 端时自动解除手机防误触锁屏（保留竖屏全屏态锁屏能力）
    LaunchedEffect(isTv, isPortraitCompanion, effectiveError) {
        if (isScreenLocked && (isTv || isPortraitCompanion || effectiveError != null)) {
            isScreenLocked = false
            showUnlockPill = false
        }
    }
    LaunchedEffect(showUnlockPill, unlockPillGeneration, isScreenLocked) {
        if (isScreenLocked && showUnlockPill) {
            delay(3_000L)
            showUnlockPill = false
        }
    }

    LaunchedEffect(isTv, showControls, controlsInteractionGeneration, overlayState.hasAnyModal, extensionOverflowMenuOpen) {
        if (showControls && !overlayState.hasAnyModal && !extensionOverflowMenuOpen) {
            val timeoutGeneration = controlsInteractionGeneration
            // TV 遥控器导航给予 8s 充裕窗口（配合所有焦点移动续命），手机保持 5s
            delay(if (isTv) 8_000L else 5_000L)
            if (shouldHidePlayerControls(
                    timeoutGeneration = timeoutGeneration,
                    currentGeneration = controlsInteractionGeneration,
                    gestureActive = gestureState.isGestureActive || sliderDragging,
                )
            ) {
                showControls = false
            }
        }
    }

    // 跨模块插件弹窗打开时收敛冲突宿主抽屉；刻意保留 TV showControls 状态（由 canHudFocus 锁焦），
    // 确保关闭弹窗后 TvPlayerOverlay 的 modalJustClosed 精准回焦原触发按钮。
    LaunchedEffect(isTv, extUi.anyExtensionModal) {
        if (extUi.anyExtensionModal) {
            viewModel.cancelAutoNextCountdown()
            showSettingsSheet = false
            showMoreActionsDrawer = false
            showInfoPanel = false
            viewModel.setShowEpisodeSheet(false)
            viewModel.setShowSiblingSubDialog(false)
        }
    }
    LaunchedEffect(
        overlayState.hasAutoNextCountdown,
        overlayState.hostModal,
        overlayState.showInfoPanel,
        overlayState.hasExtensionModal,
    ) {
        if (overlayState.hasAutoNextCountdown &&
            (overlayState.hostModal != HostPlayerModalKind.NONE ||
                overlayState.showInfoPanel ||
                overlayState.hasExtensionModal)
        ) {
            viewModel.cancelAutoNextCountdown()
        }
    }

    fun closeAllOtherDrawers(keepInfoPanel: Boolean = false) {
        viewModel.cancelAutoNextCountdown()
        showSettingsSheet = false
        showMoreActionsDrawer = false
        if (!keepInfoPanel) showInfoPanel = false
        viewModel.setShowEpisodeSheet(false)
        viewModel.setShowSiblingSubDialog(false)
        viewModel.setActiveSideDrawerExtId(null)
        controllers.values.forEach { runCatching { it.requestCloseModal() } }
    }

    fun closeTopOverlay(): Boolean = executeTopOverlayClose(
        overlayState = overlayState,
        controllers = controllers,
        onCloseSideDrawer = { viewModel.setActiveSideDrawerExtId(null) },
        onCloseInfoPanel = { showInfoPanel = false },
        onCloseSettings = { showSettingsSheet = false },
        onCloseEpisodeQueue = { viewModel.setShowEpisodeSheet(false) },
        onCloseSiblingSubs = { viewModel.setShowSiblingSubDialog(false) },
        onCloseMoreActions = { showMoreActionsDrawer = false },
        onCloseAutoNextCountdown = { viewModel.cancelAutoNextCountdown() },
        onClosePlaybackError = onBack,
    )

    val willReturnToPortraitOnBack = shouldBackReturnToPortrait(
        isTv = isTv,
        isInPipMode = isInPipMode,
        isPortraitOrientation = isPortraitOrientation,
        anyPortraitCompanion = extUi.anyPortraitCompanion,
        portraitFullscreenRequested = portraitFullscreenRequested,
        landscapeEntrySource = landscapeEntrySource,
    )

    val handleBack: () -> Unit = {
        when {
            isScreenLocked -> {
                showUnlockPill = true
                unlockPillGeneration++
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_screen_locked_hint,
                        "Screen is locked. Tap the unlock button on the left.",
                    ),
                )
            }
            closeTopOverlay() -> Unit
            willReturnToPortraitOnBack -> {
                userManuallyToggledOrientation = true
                landscapeEntrySource = LandscapeEntrySource.NONE
                orientationController.exitFullscreen()
            }
            else -> onBack()
        }
    }

    // 无条件同时组合预测返回与常规返回，互斥 enabled 防回调栈乱序；锁屏态与横屏回竖屏态关闭预测返回避免误播退出缩放动画
    var backProgress by remember { mutableFloatStateOf(0f) }
    val predictiveBackEnabled = shouldEnablePlayerPredictiveBack(
        isTv = isTv,
        hasAnyModal = overlayState.hasAnyModal,
        isScreenLocked = isScreenLocked,
        willReturnToPortrait = willReturnToPortraitOnBack,
    )
    LaunchedEffect(predictiveBackEnabled) {
        if (!predictiveBackEnabled) backProgress = 0f
    }
    PredictiveBackHandler(enabled = predictiveBackEnabled) { progressFlow ->
        try {
            progressFlow.collect { backEvent ->
                backProgress = backEvent.progress.coerceIn(0f, 1f)
            }
            backProgress = 0f
            handleBack()
        } catch (cancelled: CancellationException) {
            backProgress = 0f
            throw cancelled
        }
    }
    AppBackHandler(
        enabled = !predictiveBackEnabled && (isScreenLocked || overlayState.hasAnyModal || willReturnToPortraitOnBack),
        onBack = handleBack,
    )

    val rootFocusRequester = remember { FocusRequester() }
    val activeTvScrubCanceler = remember { mutableStateOf<(() -> Boolean)?>(null) }
    var blindSeekPreview by remember { mutableStateOf<BlindSeekPreviewState?>(null) }
    var blindSeekCommitJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            blindSeekCommitJob?.cancel()
            blindSeekCommitJob = null
        }
    }
    val cancelBlindSeek: () -> Boolean = {
        if (blindSeekPreview != null || blindSeekCommitJob != null) {
            blindSeekCommitJob?.cancel()
            blindSeekCommitJob = null
            blindSeekPreview = null
            true
        } else {
            false
        }
    }
    val stepBlindSeek: (Long) -> Unit = { deltaMs ->
        val next = stepBlindSeekPreview(
            current = blindSeekPreview,
            currentPositionMs = engine.position.value,
            durationMs = state.durationMs,
            deltaMs = deltaMs,
        )
        blindSeekPreview = next
        blindSeekCommitJob?.cancel()
        blindSeekCommitJob = scope.launch {
            delay(300L)
            val committed = blindSeekPreview ?: return@launch
            blindSeekPreview = null
            blindSeekCommitJob = null
            viewModel.performSeekTo(committed.targetPositionMs)
        }
    }

    val handleHardwareKeyDown: (KeyEvent) -> Boolean = { keyEvent ->
        dispatchPlayerHardwareKeyDown(
            keyEvent = keyEvent,
            viewModel = viewModel,
            sessionState = sessionState,
            state = state,
            showControls = showControls,
            overlayState = overlayState,
            hasPendingBlindSeek = blindSeekPreview != null,
            onStepBlindSeek = stepBlindSeek,
            onCancelBlindSeek = cancelBlindSeek,
            onStopAndExit = onBack,
            onSetShowControls = { showControls = it },
            onSetShowInfoPanel = { open ->
                if (open) {
                    if (mediaInfo == null) {
                        viewModel.showToast(
                            context.localizedStringOrFallback(
                                R.string.player_toast_media_info_loading,
                                "Loading media info…",
                            ),
                        )
                    } else {
                        closeAllOtherDrawers(keepInfoPanel = true)
                        showInfoPanel = true
                    }
                } else {
                    showInfoPanel = false
                }
            },
            onCloseTopOverlay = ::closeTopOverlay,
            onCancelActiveScrub = { activeTvScrubCanceler.value?.invoke() == true },
            onRenewControlsDeadline = ::renewControlsDeadline,
        )
    }
    val latestHandleHardwareKeyDown by rememberUpdatedState(handleHardwareKeyDown)
    DisposableEffect(onRegisterKeyEventHandler) {
        onRegisterKeyEventHandler?.invoke { event -> latestHandleHardwareKeyDown(event) }
        onDispose { onRegisterKeyEventHandler?.invoke { false } }
    }

    val screenshotEnabled = videoSurfaceView != null && (
        state.status == PlaybackStatus.READY ||
            state.status == PlaybackStatus.PLAYING ||
            state.status == PlaybackStatus.PAUSED ||
            state.status == PlaybackStatus.ENDED
        )

    // 「继续观看」进度帧自动抓帧管线（非阻塞 PixelCopy + 应用生命周期异步落盘 + 12s 防抖单飞）
    val thumbnailStore = remember(context) { PlaybackThumbnailStoreProvider.get(context.applicationContext) }
    val thumbnailGate = remember { ThumbnailCaptureGate() }
    val activeRecordKey = sessionState.prepared?.recordKey
    val hasValidVideoFrame = (
        ((mediaInfo?.width ?: 0) > 0 && (mediaInfo?.height ?: 0) > 0) ||
            ((videoSurfaceView?.width ?: 0) > 0 && state.durationMs > 0L && tracks.video.isNotEmpty())
        ) &&
        (state.status == PlaybackStatus.READY || state.status == PlaybackStatus.PLAYING || state.status == PlaybackStatus.PAUSED)

    // 注意：不能用 `rememberUpdatedState(::localFun)`，Compose 编译器会记忆绑定函数引用导致捕获首帧 `hasValidVideoFrame=false` 永不更新！
    // 直接在 lambda 内从最新的 engine/surface/state 读取实时状态。
    val latestCaptureThumbnail by rememberUpdatedState { recordKey: String?, positionMs: Long, force: Boolean ->
        if (!sessionState.recordPlaybackHistory) return@rememberUpdatedState
        val curState = engine.state.value
        val curInfo = engine.mediaInfo.value
        val surface = videoSurfaceView
        if (!recordKey.isNullOrBlank() &&
            surface != null &&
            (
                ((curInfo?.width ?: 0) > 0 && (curInfo?.height ?: 0) > 0) ||
                    (surface.width > 0 && curState.durationMs > 0L && engine.tracks.value.video.isNotEmpty())
                ) &&
            (curState.status == PlaybackStatus.READY || curState.status == PlaybackStatus.PLAYING || curState.status == PlaybackStatus.PAUSED)
        ) {
            val key = recordKey
            val nowMs = SystemClock.uptimeMillis()
            if (thumbnailGate.tryAcquire(key, positionMs, nowMs, force = force)) {
                val submitted = requestVideoThumbnailFrame(
                    surfaceView = surface,
                    onCaptured = { bitmap -> thumbnailStore.saveBitmapAsync(key, bitmap) },
                    onFinished = { ok -> thumbnailGate.onFinished(key, positionMs, SystemClock.uptimeMillis(), ok) },
                )
                if (!submitted) {
                    thumbnailGate.onFinished(key, positionMs, SystemClock.uptimeMillis(), succeeded = false)
                }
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
    // 首帧稳定 3.5s + 播放每 30s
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
    // Seek 稳定 600ms
    LaunchedEffect(viewModel, activeRecordKey, hasValidVideoFrame, sessionState.recordPlaybackHistory) {
        if (!sessionState.recordPlaybackHistory || activeRecordKey.isNullOrBlank() || !hasValidVideoFrame) return@LaunchedEffect
        viewModel.seekEvents.collectLatest { targetPosMs ->
            delay(600L)
            latestCaptureThumbnail(activeRecordKey, targetPosMs, false)
        }
    }
    val captureScreenshotAction: () -> Unit = {
        if (!screenshotInProgress) {
            screenshotInProgress = true
            scope.launch {
                val result = runSuspendCatching {
                    captureAndroidVideoScreenshot(
                        context = context,
                        surfaceView = videoSurfaceView ?: error(
                            context.localizedStringOrFallback(
                                R.string.player_err_surface_not_created,
                                "Video surface not ready",
                            ),
                        ),
                        isConstrainedMemory = viewModel.platformInfo.isConstrainedMemoryDevice,
                    )
                }
                viewModel.showToast(
                    result.fold(
                        onSuccess = { path ->
                            context.localizedStringOrFallback(
                                R.string.player_toast_screenshot_saved,
                                "Screenshot saved: $path",
                                path,
                            )
                        },
                        onFailure = { err ->
                            val detail = err.message ?: context.localizedStringOrFallback(
                                R.string.player_err_unknown,
                                "Unknown error",
                            )
                            context.localizedStringOrFallback(
                                R.string.player_toast_screenshot_failed,
                                "Screenshot failed: $detail",
                                detail,
                            )
                        },
                    ),
                )
                screenshotInProgress = false
            }
        }
    }

    val queueIndex = playbackQueue?.currentIndex ?: -1
    val queueSize = playbackQueue?.items?.size ?: 0
    val hasEpisodeQueue = queueSize > 1
    val hasPreviousEpisode = playbackQueue != null && playbackQueue.currentIndex > 0
    val hasNextEpisode = playbackQueue != null && playbackQueue.currentIndex < playbackQueue.items.lastIndex

    val controlsUiModel = PlayerControlsUiModel(
        isTv = isTv,
        showControls = showControls && !isScreenLocked,
        hasAnyModal = overlayState.hasAnyModal,
        state = state,
        mediaInfo = mediaInfo,
        playTitle = playTitle,
        showInfoPanel = effectiveShowInfoPanel,
        screenshotEnabled = screenshotEnabled,
        screenshotInProgress = screenshotInProgress,
        isPortraitCompanion = isPortraitCompanion,
        portraitFullscreenRequested = portraitFullscreenRequested,
        longPressSpeed = longPressSpeed,
        visibleExtensionActions = visibleDeclarativeExtensionActions,
        queueIndex = queueIndex,
        queueSize = queueSize,
        hasPreviousEpisode = hasPreviousEpisode,
        hasNextEpisode = hasNextEpisode,
        chapters = chapters,
        videoAspectMode = sessionState.videoAspectMode,
        activeVideoZoom = sessionState.activeVideoZoom,
        isScreenLocked = isScreenLocked,
        sleepTimerMode = sessionState.sleepTimerMode,
        sleepTimerRemainingSec = sessionState.sleepTimerRemainingSec,
    )
    val openSettingsAt: (PlayerSettingsPane) -> Unit = { pane ->
        closeAllOtherDrawers()
        settingsInitialPane = pane
        showSettingsSheet = true
    }
    val controlCallbacks = PlayerControlCallbacks(
        onBack = handleBack,
        onPlayPause = { if (state.paused) viewModel.requestPlay() else viewModel.requestPause() },
        onSeek = viewModel::performSeekTo,
        onSeekByDelta = { deltaMs ->
            val target = (engine.position.value + deltaMs).coerceIn(0L, state.durationMs.coerceAtLeast(0L))
            viewModel.performSeekTo(target)
        },
        onSliderDraggingChange = { sliderDragging = it },
        onCaptureScreenshot = captureScreenshotAction,
        onOpenSettings = { openSettingsAt(PlayerSettingsPane.SUBTITLE) },
        onOpenSettingsPane = openSettingsAt,
        onOpenMoreActions = {
            closeAllOtherDrawers()
            showMoreActionsDrawer = true
        },
        onToggleInfo = {
            if (effectiveShowInfoPanel) {
                showInfoPanel = false
            } else if (mediaInfo == null) {
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_media_info_loading,
                        "Loading media info…",
                    ),
                )
            } else {
                closeAllOtherDrawers()
                showInfoPanel = true
            }
        },
        onOpenEpisodeQueue = playbackQueue?.let {
            {
                closeAllOtherDrawers()
                viewModel.setShowEpisodeSheet(true)
            }
        },
        onPreviousEpisode = if (hasEpisodeQueue) viewModel::selectPreviousEpisode else null,
        onNextEpisode = if (hasEpisodeQueue) viewModel::selectNextEpisode else null,
        onToggleFullscreen = if (!isTv && !isInPipMode && !(isVerticalVideo && isPortraitOrientation)) {
            {
                userManuallyToggledOrientation = true
                if (!isPortraitOrientation) {
                    landscapeEntrySource = LandscapeEntrySource.NONE
                    orientationController.exitFullscreen()
                } else {
                    landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN
                    orientationController.enterFullscreen()
                }
            }
        } else {
            null
        },
        onToggleScreenLock = {
            isScreenLocked = !isScreenLocked
            if (isScreenLocked) {
                closeAllOtherDrawers()
                showControls = false
                showUnlockPill = true
                unlockPillGeneration++
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_screen_locked,
                        "Screen locked",
                    ),
                )
            } else {
                showUnlockPill = false
                renewControlsDeadline(true)
                viewModel.showToast(
                    context.localizedStringOrFallback(
                        R.string.player_toast_screen_unlocked,
                        "Screen unlocked",
                    ),
                )
            }
        },
        onResetPinchZoom = viewModel::resetPinchZoom,
        onSelectVideoAspectMode = viewModel::selectVideoAspectMode,
        onSelectSleepTimer = viewModel::setSleepTimer,
        onSeekToChapter = viewModel::seekToChapter,
        onTriggerExtensionAction = { slot ->
            if (slot.action.opensSideDrawer) {
                closeAllOtherDrawers()
                viewModel.setActiveSideDrawerExtId(slot.extensionId)
            }
            runCatching { slot.action.onClick() }
            renewControlsDeadline(false)
        },
        onRenewControlsDeadline = ::renewControlsDeadline,
        onExtensionMenuExpandedChange = { extensionOverflowMenuOpen = it },
    )

    val scaleTransform = if (backProgress > 0f && !isInPipMode) {
        val factor = 1f - backProgress * 0.1f
        Modifier.graphicsLayer { scaleX = factor; scaleY = factor }
    } else {
        Modifier
    }
    val fallbackPreviewKeyModifier = if (onRegisterKeyEventHandler == null) {
        Modifier.onPreviewKeyEvent { composeKeyEvent -> handleHardwareKeyDown(composeKeyEvent.nativeKeyEvent) }
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .then(scaleTransform)
            .focusRequester(rootFocusRequester)
            .focusProperties { canFocus = !overlayState.hasAnyModal && (!isTv || !showControls) }
            .focusable()
            .then(fallbackPreviewKeyModifier),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Option 7A 离散一步切换（无高度动画，规避 SurfaceView 打洞撕裂与 libass 重绘抖动）
            val videoContainerModifier = when {
                isInPipMode -> Modifier.fillMaxSize()
                activeCompanionCollapsed -> Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    )
                    .weight(1f)
                isPortraitCompanion -> Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    )
                    .aspectRatio(16f / 9f)
                else -> Modifier.fillMaxSize()
            }.then(
                if (onVideoBoundsChanged != null && !isTv) {
                    val lastBounds = remember { arrayOfNulls<Rect>(1) }
                    Modifier.onGloballyPositioned { coords ->
                        val b = coords.boundsInWindow()
                        if (b.width > 0f && b.height > 0f) {
                            val rect = Rect(
                                b.left.roundToInt(),
                                b.top.roundToInt(),
                                b.right.roundToInt(),
                                b.bottom.roundToInt(),
                            )
                            if (lastBounds[0] != rect) {
                                lastBounds[0] = rect
                                onVideoBoundsChanged(rect)
                            }
                        }
                    }
                } else {
                    Modifier
                },
            )
            PlayerGestureContainer(
                isTv = isTv,
                gestureState = gestureState,
                viewModel = viewModel,
                activity = activity,
                showControls = showControls,
                showInfoPanel = effectiveShowInfoPanel,
                activeSideDrawerExtId = sessionState.activeSideDrawerExtId,
                isPortraitOrientation = isPortraitOrientation,
                presentation = presentation,
                longPressSpeed = longPressSpeed,
                playbackState = state,
                chapters = chapters,
                isScreenLocked = isScreenLocked,
                isInPipMode = isInPipMode,
                onLockedTap = {
                    showUnlockPill = !showUnlockPill
                    if (showUnlockPill) unlockPillGeneration++
                },
                onToggleControls = { showControls = it },
                onDismissInfoPanel = { showInfoPanel = false },
                onRenewControlsDeadline = { renewControlsDeadline() },
                modifier = videoContainerModifier,
            ) {
                // Plane 0: SurfaceView 硬件层打洞不变量（不加 clip / alpha<1 / Offscreen），
                // 切引擎时通过 key(activeEngineKind, engineGeneration) 重建全新 SurfaceView 杜绝 EGL_BAD_ALLOC。
                key(activeEngineKind, engineGeneration) {
                    val surfaceModifier = if (activeEngineKind == PlaybackEngineKind.MEDIA3) {
                        Modifier.media3VideoAspectLayout(
                            mediaInfo = mediaInfo,
                            aspectMode = sessionState.videoAspectMode,
                            zoomFactor = sessionState.activeVideoZoom,
                        )
                    } else {
                        Modifier.fillMaxSize()
                    }
                    PlayerVideoSurface(
                        engine = engine,
                        modifier = surfaceModifier,
                        onSurfaceViewChanged = { videoSurfaceView = it },
                        onSurfaceViewDestroyed = { destroyed ->
                            if (videoSurfaceView === destroyed) {
                                videoSurfaceView = null
                            }
                        },
                    )
                }

                // Plane 1: 字幕层 + 扩展叠层（通过 overlayBrightness 透传亮度系数，0-saveLayer 顶点/滤镜直合成）
                val effectiveHdrDimmer = if (mediaInfo?.hdrInfo?.isHDR == true) {
                    sessionState.hdrOverlayBrightness.coerceIn(0.4f, 1.0f)
                } else {
                    1.0f
                }
                SideEffect {
                    viewModel.updateEffectiveOverlayBrightness(effectiveHdrDimmer)
                }
                val extensionOverlayModifier = if (isPortraitOrientation && !isTv) {
                    Modifier.clampedVideoContentRectLayout(
                        mediaInfo = mediaInfo,
                        aspectMode = sessionState.videoAspectMode,
                        zoomFactor = sessionState.activeVideoZoom,
                    ).clipToBounds()
                } else {
                    Modifier.fillMaxSize()
                }
                val renderSubtitleLayer: @Composable () -> Unit = {
                    if (activeEngineKind == PlaybackEngineKind.MEDIA3 && media3SubEngine != null) {
                        SubtitleOverlayView(
                            subtitleEngine = media3SubEngine,
                            mediaInfo = mediaInfo,
                            aspectMode = sessionState.videoAspectMode,
                            zoomFactor = sessionState.activeVideoZoom,
                            isPlaying = !state.paused && !state.buffering && state.status == PlaybackStatus.PLAYING,
                            isConstrainedMemory = viewModel.platformInfo.isConstrainedMemoryDevice,
                            frameClockAnchorProvider = { engine.frameClockAnchor.value },
                            fallbackPositionMsProvider = { engine.position.value },
                            contentVersion = subContentVersion,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                val renderExtensionOverlayLayer: @Composable () -> Unit = {
                    if (!isInPipMode && controllers.isNotEmpty()) {
                        Box(modifier = extensionOverlayModifier) {
                            controllers.values.forEach { ctrl ->
                                ctrl.VideoOverlayContent(Modifier.fillMaxSize())
                            }
                        }
                    }
                }
                if (sessionState.extensionOverlayAboveSubtitles) {
                    renderSubtitleLayer()
                    renderExtensionOverlayLayer()
                } else {
                    renderExtensionOverlayLayer()
                    renderSubtitleLayer()
                }
                if (!isInPipMode) {
                    PlayerControlsLayer(
                        uiModel = controlsUiModel,
                        callbacks = controlCallbacks,
                        positionFlow = engine.position,
                        gestureState = gestureState,
                        rootFocusRequester = rootFocusRequester,
                        onRegisterTvScrubCanceler = { activeTvScrubCanceler.value = it },
                    )
                    blindSeekPreview?.let { preview ->
                        val spacing = UvUDesignTokens.spacing
                        GestureHint(
                            text = formatSeekPreviewLabel(
                                targetMs = preview.targetPositionMs,
                                deltaMs = preview.accumulatedDeltaMs,
                                chapters = chapters,
                            ),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(
                                    top = if (isTv) spacing.tvOverscanVertical else 16.dp,
                                    start = if (isTv) spacing.tvOverscanHorizontal else 16.dp,
                                    end = if (isTv) spacing.tvOverscanHorizontal else 16.dp,
                                ),
                        )
                    }
                    if (isScreenLocked) {
                        ScreenLockOverlay(
                            showUnlockPill = showUnlockPill,
                            onUnlock = {
                                isScreenLocked = false
                                showUnlockPill = false
                                renewControlsDeadline(true)
                                viewModel.showToast(
                                    context.localizedStringOrFallback(
                                        R.string.player_toast_screen_unlocked,
                                        "Screen unlocked",
                                    ),
                                )
                            },
                        )
                    }
                }
            }

            if (isPortraitCompanion && !isInPipMode) {
                PlayerPortraitCompanionPane(
                    extensions = extensions,
                    controllers = controllers,
                    portraitCompanionExtIds = extUi.portraitCompanionExtIds,
                    activeCompanionId = extUi.activePortraitCompanionExtId,
                    onSelectCompanionExtId = viewModel::setSelectedPortraitCompanionExtId,
                    collapsed = activeCompanionCollapsed,
                )
            }
        }

        if (!isInPipMode) {
            val canSwitchEngineFromError = sessionState.credentialError == null &&
                isSwitchEngineEligibleError(effectiveError)
            PlayerGlobalOverlays(
                sessionState = sessionState,
                state = state,
                mediaInfo = mediaInfo,
                engine = engine,
                controllers = controllers,
                effectiveError = effectiveError,
                showInfoPanel = effectiveShowInfoPanel,
                hasBlockingModalForAutoNext = overlayState.hostModal != HostPlayerModalKind.NONE ||
                    overlayState.hasExtensionModal,
                portraitCompanionCollapsed = isPortraitCompanion && activeCompanionCollapsed,
                systemVolumePct = gestureState.systemVolumePct,
                perfMonitorOverlay = perfMonitorOverlay,
                activeEngineKind = activeEngineKind,
                isTv = isTv,
                onCloseSideDrawer = { viewModel.setActiveSideDrawerExtId(null) },
                onCloseInfoPanel = { showInfoPanel = false },
                onRetry = { viewModel.retryCurrentPlayback() },
                onSwitchEngineFromError = if (canSwitchEngineFromError) {
                    { target -> viewModel.switchSessionEngine(target, fromErrorOverlay = true) }
                } else {
                    null
                },
                onTriggerAutoNextNow = viewModel::triggerAutoNextNow,
                onCancelAutoNext = { viewModel.cancelAutoNextCountdown() },
                onBack = onBack,
            )

            // 全部横屏/TV 右侧抽屉与模态层统一挂载于根 Box 内，共享坐标系与 UvUPlayerOverlayTheme 暗色保护
            PlayerModalHost(
                viewModel = viewModel,
                sessionState = sessionState,
                state = state,
                tracks = tracks,
                playTitle = playTitle,
                speedPresets = speedPresets,
                playbackEndBehavior = playbackEndBehavior,
                onPlaybackEndBehaviorChange = onPlaybackEndBehaviorChange,
                showSettingsSheet = showSettingsSheet,
                settingsInitialPane = settingsInitialPane,
                onDismissSettingsSheet = { showSettingsSheet = false },
                showMoreActionsDrawer = showMoreActionsDrawer,
                onDismissMoreActionsDrawer = { showMoreActionsDrawer = false },
                controlsUiModel = controlsUiModel,
                controlCallbacks = controlCallbacks,
                onPickExternalSubtitle = if (canPickLocalFile) {
                    {
                        safeLaunchOpenDocument(
                            pickSubLauncher,
                            arrayOf("*/*"),
                        ) {
                            viewModel.showToast(
                                context.localizedStringOrFallback(
                                    R.string.player_toast_no_file_picker_sub,
                                    "No system file picker available to browse subtitle files",
                                ),
                            )
                        }
                    }
                } else {
                    null
                },
                onPickSecondaryLocalSubtitle = if (canPickLocalFile) {
                    {
                        safeLaunchOpenDocument(
                            pickSecondarySubLauncher,
                            arrayOf("*/*"),
                        ) {
                            viewModel.showToast(
                                context.localizedStringOrFallback(
                                    R.string.player_toast_no_file_picker_sub,
                                    "No system file picker available to browse subtitle files",
                                ),
                            )
                        }
                    }
                } else {
                    null
                },
                mediaInfo = mediaInfo,
                hasExtensions = extensions.isNotEmpty(),
                onSwitchSessionEngine = { target -> viewModel.switchSessionEngine(target, fromErrorOverlay = false) },
                activeEngineKind = activeEngineKind,
                isTv = isTv,
            )
        }
    }
}

/** Media3 SurfaceView 零图层精确宽高比/裁剪/缩放布局（严禁使用 graphicsLayer/clip 破坏 SurfaceView 硬件打洞）。 */
private fun Modifier.media3VideoAspectLayout(
    mediaInfo: io.github.beingnoability.uvuplayer.core.player.MediaInfo?,
    aspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode,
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
    val targetW = rect.width.roundToInt().coerceAtLeast(1)
    val targetH = rect.height.roundToInt().coerceAtLeast(1)
    val placeable = measurable.measure(Constraints.fixed(targetW, targetH))
    layout(cw, ch) {
        placeable.place(rect.left.roundToInt(), rect.top.roundToInt())
    }
}

/** 竖屏模式下将弹幕等扩展覆盖层精准框定于实际视频内容区并与容器 `[0..cw, 0..ch]` 求交，防 FILL/缩放溢出。 */
private fun Modifier.clampedVideoContentRectLayout(
    mediaInfo: io.github.beingnoability.uvuplayer.core.player.MediaInfo?,
    aspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode,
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
    val targetW = (right - left).coerceAtLeast(1)
    val targetH = (bottom - top).coerceAtLeast(1)
    val placeable = measurable.measure(Constraints.fixed(targetW, targetH))
    layout(cw, ch) {
        placeable.place(left, top)
    }
}
